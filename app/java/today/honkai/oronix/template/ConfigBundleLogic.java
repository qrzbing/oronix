package today.honkai.oronix.template;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.MalformedURLException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import today.honkai.oronix.I18n;
import today.honkai.oronix.S;
import today.honkai.oronix.core.GithubMirrorPolicy;
import today.honkai.oronix.core.GuestConfigLogic;
import today.honkai.oronix.core.JsonStream;
import today.honkai.oronix.core.MirrorLogic;
import today.honkai.oronix.display.ExternalDisplayLogic;
import today.honkai.oronix.display.HudLogic;
import today.honkai.oronix.display.ViewportLayoutLogic;
import today.honkai.oronix.distro.DesktopEntryLogic;
import today.honkai.oronix.input.GraphicsTabletLogic;
import today.honkai.oronix.input.ImePolicyLogic;
import today.honkai.oronix.input.KeyBridgeLogic;
import today.honkai.oronix.input.KeybindingLogic;
import today.honkai.oronix.platform.AudioFocusLogic;
import today.honkai.oronix.platform.CastAtlasLogic;
import today.honkai.oronix.platform.CastProtocolLogic;
import today.honkai.oronix.store.NixStoreLogic;

/**
 * Pure-JVM portable JSON configuration bundle schema (v1), serializer, streaming parser,
 * strict security risk inspector, TemplateSpec converter, and sync URL normalizer.
 * Zero android.* and zero org.json.* dependencies.
 */
public final class ConfigBundleLogic {
    public static final int SCHEMA_VERSION = 1;
    public static final String FORMAT_ID = "oronix-config";
    public static final String KIND_INSTANCE = "instance";
    public static final String KIND_BACKUP = "backup";
    public static final int MAX_BUNDLE_BYTES = 2 * 1024 * 1024;

    static final int MAX_INSTANCES = 64;
    static final int MAX_PACKAGES = 128;
    static final int MAX_OVERRIDES = 128;
    static final int MAX_CUSTOM_APPS = 64;
    static final int MAX_CUSTOM_MIRRORS = 32;
    static final int MAX_EXTRA_CACHES = 32;
    static final int MAX_CUSTOM_SOURCES = 32;
    private static final int MAX_SYNC_URL_LEN = 2048;

    private static final String THEME_SYSTEM = "system";
    private static final String THEME_LIGHT = "light";
    private static final String THEME_DARK = "dark";
    private static final String TOUCH_DIRECT = "direct";
    private static final String TOUCH_TRACKPAD = "trackpad";

    private static final DateTimeFormatter FILE_DATE_FMT =
        DateTimeFormatter.ofPattern("yyyyMMdd", Locale.US).withZone(ZoneOffset.UTC);

    private ConfigBundleLogic() {}

    /* ======================== DATA MODELS ======================== */

    public static final class PackageSpec {
        public final String sourceId;
        public final String attr;
        public final boolean allowUnfree;

        public PackageSpec(String sourceId, String attr, boolean allowUnfree) {
            String sid = sourceId != null ? sourceId.trim() : "";
            this.sourceId = NixStoreLogic.isValidSourceId(sid) ? sid : "";
            String rawAttr = attr != null ? attr.trim() : "";
            this.attr = NixStoreLogic.stripSystemAttrPrefix(rawAttr);
            this.allowUnfree = allowUnfree;
        }

        public boolean isValid() {
            return !sourceId.isEmpty()
                && NixStoreLogic.isValidSourceId(sourceId)
                && NixStoreLogic.isValidAttr(attr);
        }

        public boolean isBuiltinSource() {
            return NixStoreLogic.isBuiltinSourceId(sourceId);
        }
    }

    public static final class AppOverrideSpec {
        public String extraArgs = "";
        public String extraEnv = "";
        public Boolean compatGlycin;
        public Boolean compatSandbox;
        public int scale120;
        public String orientation = "";
        public String imeMode = "";
        public boolean disableAutoIme;
        public String imeAutoPopup = "";
        public String hwKbdMode = "";
        public String hwKbdAutoShow = "";
        public String floatingBtnMode = "";
        public String imeDismissPolicy = "";
        public String backMode = "";
        public String windowSize = "";
        public String recipe = "";
        public boolean hidden;

        public boolean isEmpty() {
            return (extraArgs == null || extraArgs.trim().isEmpty())
                && (extraEnv == null || extraEnv.trim().isEmpty())
                && !hasSafeFields();
        }

        public boolean hasSafeFields() {
            return compatGlycin != null
                || compatSandbox != null
                || scale120 > 0
                || (orientation != null && !orientation.isEmpty())
                || (imeMode != null && !imeMode.isEmpty())
                || disableAutoIme
                || (imeAutoPopup != null && !imeAutoPopup.isEmpty())
                || (hwKbdMode != null && !hwKbdMode.isEmpty())
                || (hwKbdAutoShow != null && !hwKbdAutoShow.isEmpty())
                || (floatingBtnMode != null && !floatingBtnMode.isEmpty())
                || (imeDismissPolicy != null && !imeDismissPolicy.isEmpty())
                || (backMode != null && !backMode.isEmpty())
                || (windowSize != null && !windowSize.isEmpty())
                || (recipe != null && !recipe.isEmpty())
                || hidden;
        }
    }

    public static final class CustomAppSpec {
        public final String key;
        public final String name;
        public final String exec;
        public final boolean terminal;
        public final String workDir;

        public CustomAppSpec(String key, String name, String exec, boolean terminal, String workDir) {
            this.key = sanitizeSingleLine(key, 128);
            this.name = sanitizeSingleLine(name, 128);
            this.exec = sanitizeSingleLine(exec, 1024);
            this.terminal = terminal;
            this.workDir = sanitizeWorkDir(workDir);
        }

        public boolean isValid() {
            return !key.isEmpty() && !name.isEmpty() && !exec.isEmpty();
        }
    }

    public static final class InstanceBundle {
        public String name = "";
        public String description = "";
        public String baseProfile = "";
        public Boolean fakeRoot;
        public String username = "";
        public String shell = "";
        public String lang = "";
        public Boolean zink;
        public String guestGpuMode = "";
        public Boolean compatGlycin;
        public Boolean compatSandbox;
        public int scale120;
        public String extraEnv = "";
        public String mirrorId = "";
        public Boolean sharedSsh;

        /* Backup-only sensitive fields (always stripped in share mode). */
        public String proxy = "";
        public String binds = "";
        public String vkIcd = "";

        public final List<PackageSpec> packages = new ArrayList<>();
        public final Map<String, AppOverrideSpec> appOverrides = new LinkedHashMap<>();
        public final List<CustomAppSpec> customApps = new ArrayList<>();

        public String effectiveDisplayName() {
            if (name != null && !name.trim().isEmpty()) return name.trim();
            return "Nix";
        }

        public String effectiveBaseProfile() {
            return GuestConfigLogic.normalizeBaseProfile(baseProfile);
        }

        public boolean hasBaseInstanceSettings() {
            return (baseProfile != null && !baseProfile.isEmpty())
                || fakeRoot != null
                || (username != null && !username.isEmpty())
                || (shell != null && !shell.isEmpty())
                || (lang != null && !lang.isEmpty())
                || zink != null
                || !GuestConfigLogic.normalizeBundleGuestGpuMode(guestGpuMode).isEmpty()
                || compatGlycin != null || compatSandbox != null
                || scale120 > 0
                || (extraEnv != null && !extraEnv.trim().isEmpty())
                || (mirrorId != null && !mirrorId.isEmpty())
                || sharedSsh != null
                || (proxy != null && !proxy.isEmpty())
                || (binds != null && !binds.isEmpty())
                || (vkIcd != null && !vkIcd.isEmpty());
        }

        public boolean hasAnythingToImport() {
            return hasBaseInstanceSettings()
                || !packages.isEmpty()
                || !appOverrides.isEmpty()
                || !customApps.isEmpty();
        }
    }

    public static final class DisplayAndInputSettings {
        public String appLang;
        public String theme;
        public String statusBarMode;
        public Integer cutoutMaxDp;
        public String imeMode;
        /** Touch auto-show threshold (focus / tap / manual). Legacy boolean "imeAutoPopup" is read as true -> focus, false -> tap. */
        public String imeAutoShow;
        public String imeDismissPolicy;
        public String backMode;
        public Boolean hudEnabled;
        public Boolean debugImeHud;
        public Boolean debugImeOverlay;
        public String hudPosition;
        public String extDisplayMode;
        public Boolean extAutoProject;
        public String extResolution;
        public Boolean extOledDim;
        public Boolean extModBarRight;
        public String extDockPos;
        public String extHwKbdMode;
        public String localHwKbdMode;
        public Boolean hwKbdAutoShow;
        public String imeFloatingBtnMode;
        public String imeFloatingBtnTapAction;
        public String imeFloatingBtnLongPressAction;
        public Boolean imeSwitchToast;
        public String localHwKbdImeWindow; /* legacy backup read compatibility */
        public String fileDialogMode;
        public String castCodec;
        public String castResCap;
        public String touchMode;
        public Float trackpadSensitivity;
        public Boolean trackpadNaturalScroll;
        public Boolean trackpadTapClick;
        public Boolean modRailEnabled;
        public Boolean modRailRight;
        public Float modRailY;
        public Boolean threeFingerMmb;
        public String keybindings;
        public String keyBridgeScope;
        public Boolean gamepadEnabled;
        public Boolean gamepadRumbleEnabled;
        public String audioFocusPolicy;
        public Boolean micEnabled;
        public String micPreset;
        public String extTabletMode;
        public Boolean extTabletProportions;
        public Float extTabletAreaScale;
        public String extTabletCursorStyle;
        public Boolean extTabletLeftHanded;
        public Boolean extTabletHideDock;
        public Boolean keepCpuAwake;

        public boolean isEmpty() {
            return appLang == null && theme == null && statusBarMode == null && cutoutMaxDp == null
                && imeMode == null && imeAutoShow == null && imeDismissPolicy == null
                && backMode == null && hudEnabled == null && debugImeHud == null && debugImeOverlay == null && hudPosition == null
                && extDisplayMode == null && extAutoProject == null && extResolution == null
                && extOledDim == null && extModBarRight == null && extDockPos == null
                && extHwKbdMode == null && localHwKbdMode == null
                && hwKbdAutoShow == null && imeFloatingBtnMode == null
                && imeFloatingBtnTapAction == null && imeFloatingBtnLongPressAction == null
                && imeSwitchToast == null
                && localHwKbdImeWindow == null
                && fileDialogMode == null
                && castCodec == null && castResCap == null && touchMode == null
                && trackpadSensitivity == null && trackpadNaturalScroll == null && trackpadTapClick == null
                && modRailEnabled == null && modRailRight == null && modRailY == null
                && threeFingerMmb == null && keybindings == null && keyBridgeScope == null
                && gamepadEnabled == null && gamepadRumbleEnabled == null && audioFocusPolicy == null
                && micEnabled == null && micPreset == null && extTabletMode == null
                && extTabletProportions == null && extTabletAreaScale == null && extTabletCursorStyle == null
                && extTabletLeftHanded == null && extTabletHideDock == null && keepCpuAwake == null;
        }
    }

    public static final class NetworkAndMirrorsSettings {
        /* Safe fields */
        public String mirror;
        public Boolean syncMirrors;
        public String githubMirrorMode;
        public String githubCustomMirror;
        public String userAgent;
        public Boolean autoCheckUpdates;
        public Boolean updatesWifiOnly;

        /* Sensitive / opt-in fields */
        public String proxy;
        public final List<MirrorLogic.MirrorSpec> customMirrors = new ArrayList<>();
        public final List<MirrorLogic.ExtraCacheSpec> extraCaches = new ArrayList<>();
        public final List<NixStoreLogic.SourceSpec> customSources = new ArrayList<>();
        public final List<TemplateSourceLogic.TemplateSourceSpec> customTemplateSources = new ArrayList<>();
        public Boolean castAllowRemoteProxy;
        public Boolean castAllowLanHttp;
        public Boolean castAllowLanLauncher;

        public boolean hasSafeFields() {
            if (mirror != null || syncMirrors != null || githubMirrorMode != null
                    || githubCustomMirror != null || userAgent != null
                    || autoCheckUpdates != null || updatesWifiOnly != null) {
                return true;
            }
            for (MirrorLogic.ExtraCacheSpec c : extraCaches) {
                if (c != null && MirrorLogic.isBuiltinExtraCacheId(c.id)) return true;
            }
            return false;
        }

        public boolean hasSensitiveFields() {
            if ((proxy != null && !proxy.isEmpty())
                    || !customMirrors.isEmpty()
                    || !customSources.isEmpty()
                    || !customTemplateSources.isEmpty()
                    || Boolean.TRUE.equals(castAllowRemoteProxy)
                    || Boolean.TRUE.equals(castAllowLanHttp)
                    || Boolean.TRUE.equals(castAllowLanLauncher)) {
                return true;
            }
            for (MirrorLogic.ExtraCacheSpec c : extraCaches) {
                if (c != null && !MirrorLogic.isBuiltinExtraCacheId(c.id)) return true;
            }
            return false;
        }

        public boolean isEmpty() {
            return !hasSafeFields() && !hasSensitiveFields()
                && castAllowRemoteProxy == null && castAllowLanHttp == null && castAllowLanLauncher == null;
        }
    }

    public static final class GpuAndSystemSettings {
        /* Safe fields */
        public String hostGpuMode;
        public Boolean zink;
        public Boolean compatGlycin;
        public Boolean compatSandbox;
        public Boolean experimentalVgbm;
        public Boolean allowDataControl;
        public String lang;

        /* Sensitive / opt-in fields */
        public String vkIcd;
        public String binds;

        public boolean hasSafeFields() {
            return hostGpuMode != null || zink != null || compatGlycin != null
                || compatSandbox != null || experimentalVgbm != null
                || allowDataControl != null || lang != null;
        }

        public boolean hasSensitiveFields() {
            return (vkIcd != null && !vkIcd.isEmpty()) || (binds != null && !binds.isEmpty());
        }

        public boolean isEmpty() {
            return !hasSafeFields() && !hasSensitiveFields();
        }
    }

    public static final class GlobalSettings {
        public final DisplayAndInputSettings displayAndInput = new DisplayAndInputSettings();
        public final NetworkAndMirrorsSettings networkAndMirrors = new NetworkAndMirrorsSettings();
        public final GpuAndSystemSettings gpuAndSystem = new GpuAndSystemSettings();

        public boolean hasDisplayAndInput() { return !displayAndInput.isEmpty(); }
        public boolean hasNetworkAndMirrors() { return networkAndMirrors.hasSafeFields(); }
        public boolean hasGpuAndSystem() { return gpuAndSystem.hasSafeFields(); }

        public int safeCategoryCount() {
            int n = 0;
            if (hasDisplayAndInput()) n++;
            if (hasNetworkAndMirrors()) n++;
            if (hasGpuAndSystem()) n++;
            return n;
        }

        public boolean isEmpty() {
            return displayAndInput.isEmpty() && networkAndMirrors.isEmpty() && gpuAndSystem.isEmpty();
        }
    }

    public static final class ConfigBundle {
        public int schemaVersion = SCHEMA_VERSION;
        public String format = FORMAT_ID;
        public String kind = KIND_INSTANCE;
        public boolean legacyRawPreset;
        public long exportedAtMs;
        public String appVersion = "";
        public final GlobalSettings globalSettings = new GlobalSettings();
        public InstanceBundle instance;
        public final List<InstanceBundle> instances = new ArrayList<>();
        public final List<String> blockedWarnings = new ArrayList<>();

        public boolean isBackup() { return KIND_BACKUP.equals(kind); }
        public boolean isInstance() { return KIND_INSTANCE.equals(kind); }

        public List<InstanceBundle> allInstances() {
            if (isInstance()) {
                return instance != null ? Collections.singletonList(instance) : Collections.emptyList();
            }
            return Collections.unmodifiableList(instances);
        }

        public int totalPackageCount() {
            int n = 0;
            for (InstanceBundle ib : allInstances()) {
                if (ib != null) n += ib.packages.size();
            }
            return n;
        }
    }

    public static final class ImportRiskReport {
        public final List<String> blockedWarnings;
        public final List<String> customApps;
        public final List<String> extraEnvAndArgs;
        public final List<String> networkAndSources;
        public final List<String> hostBindsAndIcd;
        public final List<String> nonBuiltinPackages;

        ImportRiskReport(List<String> blockedWarnings, List<String> customApps,
                         List<String> extraEnvAndArgs, List<String> networkAndSources,
                         List<String> hostBindsAndIcd, List<String> nonBuiltinPackages) {
            this.blockedWarnings = Collections.unmodifiableList(blockedWarnings);
            this.customApps = Collections.unmodifiableList(customApps);
            this.extraEnvAndArgs = Collections.unmodifiableList(extraEnvAndArgs);
            this.networkAndSources = Collections.unmodifiableList(networkAndSources);
            this.hostBindsAndIcd = Collections.unmodifiableList(hostBindsAndIcd);
            this.nonBuiltinPackages = Collections.unmodifiableList(nonBuiltinPackages);
        }

        public boolean hasBlockedWarnings() { return !blockedWarnings.isEmpty(); }
        public boolean hasCustomApps() { return !customApps.isEmpty(); }
        public boolean hasExtraEnvAndArgs() { return !extraEnvAndArgs.isEmpty(); }
        public boolean hasNetworkAndSources() { return !networkAndSources.isEmpty(); }
        public boolean hasHostBindsAndIcd() { return !hostBindsAndIcd.isEmpty(); }
        public boolean hasNonBuiltinPackages() { return !nonBuiltinPackages.isEmpty(); }

        public boolean hasSensitiveItems() {
            return hasCustomApps() || hasExtraEnvAndArgs() || hasNetworkAndSources() || hasHostBindsAndIcd();
        }
    }

    public static final class ImportOptions {
        public boolean applyDisplayAndInput;
        public boolean applyNetworkAndMirrors;
        public boolean applyGpuAndSystem;

        /* Opt-in sensitive controls — ALWAYS default false (never silently applied). */
        public boolean allowCustomApps;
        public boolean allowExtraEnvAndArgs;
        public boolean allowNetworkAndSources;
        public boolean allowHostBindsAndIcd;

        public static ImportOptions defaultFor(ConfigBundle bundle) {
            ImportOptions o = new ImportOptions();
            if (bundle != null && bundle.isBackup()) {
                o.applyDisplayAndInput = bundle.globalSettings.hasDisplayAndInput();
                o.applyNetworkAndMirrors = bundle.globalSettings.hasNetworkAndMirrors();
                o.applyGpuAndSystem = bundle.globalSettings.hasGpuAndSystem();
            }
            return o;
        }
    }

    /* ======================== FILENAME HELPERS ======================== */

    public static String suggestBackupFilename(long epochMs) {
        long ms = epochMs > 0L ? epochMs : System.currentTimeMillis();
        return "oronix-backup-" + FILE_DATE_FMT.format(Instant.ofEpochMilli(ms)) + ".oronix.json";
    }

    public static String suggestInstanceFilename(String safeIdOrName) {
        String id = safeSlug(safeIdOrName);
        if (id.isEmpty()) id = "instance";
        return "oronix-" + id + ".oronix.json";
    }

    private static String safeSlug(String raw) {
        if (raw == null) return "";
        String lower = raw.trim().toLowerCase(Locale.ROOT);
        StringBuilder sb = new StringBuilder();
        char prev = 0;
        for (int i = 0; i < lower.length() && sb.length() < 40; i++) {
            char c = lower.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')) {
                sb.append(c);
                prev = c;
            } else if ((c == '-' || c == '_' || c == ' ') && sb.length() > 0 && prev != '-') {
                sb.append('-');
                prev = '-';
            }
        }
        while (sb.length() > 0 && sb.charAt(sb.length() - 1) == '-') sb.setLength(sb.length() - 1);
        return sb.toString();
    }

    /* ======================== SERIALIZER ======================== */

    /**
     * Serializes a {@link ConfigBundle} into pretty-printed RFC 8259 JSON.
     * In {@code kind: "instance"} (share mode), machine-local/sensitive fields ({@code proxy},
     * {@code binds}, {@code vkIcd}) are ALWAYS stripped.
     */
    public static String serialize(ConfigBundle bundle) {
        if (bundle == null) throw new IllegalArgumentException("bundle == null");
        JsonWriter w = new JsonWriter();
        w.beginObj();
        w.fieldInt("schemaVersion", SCHEMA_VERSION);
        w.fieldStr("format", FORMAT_ID);
        String kind = KIND_BACKUP.equals(bundle.kind) ? KIND_BACKUP : KIND_INSTANCE;
        w.fieldStr("kind", kind);
        if (bundle.exportedAtMs > 0L) w.fieldLong("exportedAtMs", bundle.exportedAtMs);
        String ver = sanitizeSingleLine(bundle.appVersion, 64);
        if (!ver.isEmpty()) w.fieldStr("appVersion", ver);

        if (KIND_INSTANCE.equals(kind)) {
            InstanceBundle ib = bundle.instance != null ? bundle.instance : new InstanceBundle();
            writeInstanceContent(w, ib, false);
        } else {
            w.key("globalSettings");
            writeGlobalSettings(w, bundle.globalSettings);
            w.key("instances");
            w.beginArr();
            int count = 0;
            for (InstanceBundle ib : bundle.instances) {
                if (ib == null || count >= MAX_INSTANCES) continue;
                w.arrElem();
                w.beginObj();
                writeInstanceContent(w, ib, true);
                w.endObj();
                count++;
            }
            w.endArr();
        }

        w.endObj();
        w.newline();
        return w.toString();
    }

    private static void writeGlobalSettings(JsonWriter w, GlobalSettings gs) {
        w.beginObj();
        if (gs != null) {
            if (!gs.displayAndInput.isEmpty()) {
                w.key("displayAndInput");
                writeDisplayAndInput(w, gs.displayAndInput);
            }
            if (!gs.networkAndMirrors.isEmpty()) {
                w.key("networkAndMirrors");
                writeNetworkAndMirrors(w, gs.networkAndMirrors);
                if (gs.networkAndMirrors.castAllowRemoteProxy != null
                        || gs.networkAndMirrors.castAllowLanHttp != null
                        || gs.networkAndMirrors.castAllowLanLauncher != null) {
                    w.key("networkSensitive");
                    w.beginObj();
                    if (gs.networkAndMirrors.castAllowRemoteProxy != null) {
                        w.fieldBool("castAllowRemoteProxy", gs.networkAndMirrors.castAllowRemoteProxy);
                    }
                    if (gs.networkAndMirrors.castAllowLanHttp != null) {
                        w.fieldBool("castAllowLanHttp", gs.networkAndMirrors.castAllowLanHttp);
                    }
                    if (gs.networkAndMirrors.castAllowLanLauncher != null) {
                        w.fieldBool("castAllowLanLauncher", gs.networkAndMirrors.castAllowLanLauncher);
                    }
                    w.endObj();
                }
            }
            if (!gs.gpuAndSystem.isEmpty()) {
                w.key("gpuAndSystem");
                writeGpuAndSystem(w, gs.gpuAndSystem);
            }
        }
        w.endObj();
    }

    private static void writeDisplayAndInput(JsonWriter w, DisplayAndInputSettings d) {
        w.beginObj();
        if (d.appLang != null) w.fieldStr("appLang", I18n.normalizeConfiguredTag(d.appLang));
        if (d.theme != null) w.fieldStr("theme", normalizeTheme(d.theme));
        if (d.statusBarMode != null) w.fieldStr("statusBarMode", ViewportLayoutLogic.normalizeStatusBarMode(d.statusBarMode));
        if (d.cutoutMaxDp != null) w.fieldInt("cutoutMaxDp", ViewportLayoutLogic.normalizeCutoutMaxDp(d.cutoutMaxDp));
        if (d.imeMode != null) w.fieldStr("imeMode", ImePolicyLogic.normalizeImeMode(d.imeMode));
        if (d.imeAutoShow != null) w.fieldStr("imeAutoShow", ImePolicyLogic.normalizeAutoShow(d.imeAutoShow));
        if (d.imeDismissPolicy != null) w.fieldStr("imeDismissPolicy", ImePolicyLogic.normalizeDismissPolicy(d.imeDismissPolicy));
        if (d.backMode != null) w.fieldStr("backMode", ViewportLayoutLogic.normalizeBackMode(d.backMode));
        if (d.hudEnabled != null) w.fieldBool("hudEnabled", d.hudEnabled);
        if (d.debugImeHud != null) w.fieldBool("debugImeHud", d.debugImeHud);
        if (d.debugImeOverlay != null) w.fieldBool("debugImeOverlay", d.debugImeOverlay);
        if (d.hudPosition != null) w.fieldStr("hudPosition", HudLogic.normalizePosition(d.hudPosition));
        if (d.extDisplayMode != null) w.fieldStr("extDisplayMode", ExternalDisplayLogic.normalizeExtDisplayMode(d.extDisplayMode));
        if (d.extAutoProject != null) w.fieldBool("extAutoProject", d.extAutoProject);
        if (d.extResolution != null) w.fieldStr("extResolution", ExternalDisplayLogic.normalizeResMode(d.extResolution));
        if (d.extOledDim != null) w.fieldBool("extOledDim", d.extOledDim);
        if (d.extModBarRight != null) w.fieldBool("extModBarRight", d.extModBarRight);
        if (d.extDockPos != null) w.fieldStr("extDockPos", ExternalDisplayLogic.normalizeDockPos(d.extDockPos));
        if (d.extHwKbdMode != null) w.fieldStr("extHwKbdMode", ImePolicyLogic.normalizeHwKbdModeOverride(d.extHwKbdMode));
        if (d.localHwKbdMode != null) w.fieldStr("localHwKbdMode", ExternalDisplayLogic.normalizeHwKbdMode(d.localHwKbdMode));
        if (d.hwKbdAutoShow != null) w.fieldBool("hwKbdAutoShow", d.hwKbdAutoShow);
        if (d.imeFloatingBtnMode != null) w.fieldStr("imeFloatingBtnMode", ImePolicyLogic.normalizeFloatingBtnMode(d.imeFloatingBtnMode));
        if (d.imeFloatingBtnTapAction != null) w.fieldStr("imeFloatingBtnTapAction", ImePolicyLogic.normalizeFloatingBtnTapAction(d.imeFloatingBtnTapAction));
        if (d.imeFloatingBtnLongPressAction != null) w.fieldStr("imeFloatingBtnLongPressAction", ImePolicyLogic.normalizeFloatingBtnLongPressAction(d.imeFloatingBtnLongPressAction));
        if (d.imeSwitchToast != null) w.fieldBool("imeSwitchToast", d.imeSwitchToast);
        if (d.localHwKbdImeWindow != null) w.fieldStr("localHwKbdImeWindow", ImePolicyLogic.normalizeHwKbdImeWindowMode(d.localHwKbdImeWindow));
        if (d.fileDialogMode != null) w.fieldStr("fileDialogMode", ExternalDisplayLogic.normalizeFileDialogMode(d.fileDialogMode));
        if (d.castCodec != null) w.fieldStr("castCodec", CastProtocolLogic.normalizeCodecPref(d.castCodec));
        if (d.castResCap != null) w.fieldStr("castResCap", CastAtlasLogic.normalizeResCap(d.castResCap));
        if (d.touchMode != null) w.fieldStr("touchMode", normalizeTouchMode(d.touchMode));
        if (d.trackpadSensitivity != null) w.fieldFloat("trackpadSensitivity", clampTrackpadSensitivity(d.trackpadSensitivity));
        if (d.trackpadNaturalScroll != null) w.fieldBool("trackpadNaturalScroll", d.trackpadNaturalScroll);
        if (d.trackpadTapClick != null) w.fieldBool("trackpadTapClick", d.trackpadTapClick);
        if (d.modRailEnabled != null) w.fieldBool("modRailEnabled", d.modRailEnabled);
        if (d.modRailRight != null) w.fieldBool("modRailRight", d.modRailRight);
        if (d.modRailY != null) w.fieldFloat("modRailY", clampUnit(d.modRailY, 0.5f));
        if (d.threeFingerMmb != null) w.fieldBool("threeFingerMmb", d.threeFingerMmb);
        if (d.keybindings != null) w.fieldStr("keybindings", KeybindingLogic.Config.decode(d.keybindings).encode());
        if (d.keyBridgeScope != null) w.fieldStr("keyBridgeScope", KeyBridgeLogic.normalizeScope(d.keyBridgeScope));
        if (d.gamepadEnabled != null) w.fieldBool("gamepadEnabled", d.gamepadEnabled);
        if (d.gamepadRumbleEnabled != null) w.fieldBool("gamepadRumbleEnabled", d.gamepadRumbleEnabled);
        if (d.audioFocusPolicy != null) w.fieldStr("audioFocusPolicy", AudioFocusLogic.normalizePolicy(d.audioFocusPolicy));
        if (d.micEnabled != null) w.fieldBool("micEnabled", d.micEnabled);
        if (d.micPreset != null) w.fieldStr("micPreset", AudioFocusLogic.normalizeMicPreset(d.micPreset));
        if (d.extTabletMode != null) w.fieldStr("extTabletMode", GraphicsTabletLogic.normalizeMode(d.extTabletMode));
        if (d.extTabletProportions != null) w.fieldBool("extTabletProportions", d.extTabletProportions);
        if (d.extTabletAreaScale != null) w.fieldFloat("extTabletAreaScale", GraphicsTabletLogic.clampAreaScale(d.extTabletAreaScale));
        if (d.extTabletCursorStyle != null) w.fieldStr("extTabletCursorStyle", GraphicsTabletLogic.normalizeCursorStyle(d.extTabletCursorStyle));
        if (d.extTabletLeftHanded != null) w.fieldBool("extTabletLeftHanded", d.extTabletLeftHanded);
        if (d.extTabletHideDock != null) w.fieldBool("extTabletHideDock", d.extTabletHideDock);
        if (d.keepCpuAwake != null) w.fieldBool("keepCpuAwake", d.keepCpuAwake);
        w.endObj();
    }

    private static void writeNetworkAndMirrors(JsonWriter w, NetworkAndMirrorsSettings n) {
        w.beginObj();
        if (n.mirror != null && !n.mirror.isEmpty()) w.fieldStr("mirror", sanitizeSingleLine(n.mirror, 64));
        if (n.syncMirrors != null) w.fieldBool("syncMirrors", n.syncMirrors);
        if (n.githubMirrorMode != null) w.fieldStr("githubMirrorMode", normalizeGithubMirrorMode(n.githubMirrorMode));
        if (n.githubCustomMirror != null && !n.githubCustomMirror.isEmpty()) {
            String gm = MirrorLogic.normalizeUrl(n.githubCustomMirror);
            if (!gm.isEmpty()) w.fieldStr("githubCustomMirror", gm);
        }
        if (n.userAgent != null && !n.userAgent.isEmpty()) {
            String ua = MirrorLogic.sanitizeHeaderValue(n.userAgent);
            if (!ua.isEmpty()) w.fieldStr("userAgent", ua);
        }
        if (n.autoCheckUpdates != null) w.fieldBool("autoCheckUpdates", n.autoCheckUpdates);
        if (n.updatesWifiOnly != null) w.fieldBool("updatesWifiOnly", n.updatesWifiOnly);
        if (n.proxy != null && !n.proxy.isEmpty()) {
            String px = GuestConfigLogic.normalizeProxySpec(n.proxy);
            if (px != null && !px.isEmpty()) w.fieldStr("proxy", px);
        }
        if (!n.customMirrors.isEmpty()) {
            w.key("customMirrors");
            w.beginArr();
            int cnt = 0;
            for (MirrorLogic.MirrorSpec m : n.customMirrors) {
                if (m == null || m.builtin || m.id.isEmpty() || MirrorLogic.isBuiltinId(m.id) || !m.hasAnyUrl()) continue;
                if (cnt++ >= MAX_CUSTOM_MIRRORS) break;
                w.arrElem();
                w.beginObj();
                w.fieldStr("id", m.id);
                w.fieldStr("name", m.name);
                if (!m.baseUrl.isEmpty()) w.fieldStr("baseUrl", m.baseUrl);
                if (!m.alpine.isEmpty()) w.fieldStr("alpine", m.alpine);
                if (!m.nix.isEmpty()) w.fieldStr("nix", m.nix);
                w.endObj();
            }
            w.endArr();
        }
        if (!n.extraCaches.isEmpty()) {
            w.key("extraCaches");
            w.beginArr();
            int cnt = 0;
            for (MirrorLogic.ExtraCacheSpec c : n.extraCaches) {
                if (c == null || c.id.isEmpty() || c.url.isEmpty()) continue;
                if (cnt++ >= MAX_EXTRA_CACHES) break;
                w.arrElem();
                w.beginObj();
                w.fieldStr("id", c.id);
                if (!c.name.isEmpty()) w.fieldStr("name", c.name);
                w.fieldStr("url", c.url);
                if (!c.publicKey.isEmpty()) w.fieldStr("publicKey", c.publicKey);
                if (c.priority > 0) w.fieldInt("priority", c.priority);
                w.fieldBool("enabled", c.enabled);
                w.endObj();
            }
            w.endArr();
        }
        if (!n.customSources.isEmpty()) {
            w.key("customSources");
            w.beginArr();
            int cnt = 0;
            for (NixStoreLogic.SourceSpec s : n.customSources) {
                if (s == null || s.builtin || !NixStoreLogic.isValidSourceId(s.id)
                        || NixStoreLogic.isBuiltinSourceId(s.id) || s.flakeUrl.isEmpty()) continue;
                if (cnt++ >= MAX_CUSTOM_SOURCES) break;
                w.arrElem();
                w.beginObj();
                w.fieldStr("id", s.id);
                w.fieldStr("name", s.name);
                w.fieldStr("flakeUrl", s.flakeUrl);
                if (!s.indexUrl.isEmpty()) w.fieldStr("indexUrl", s.indexUrl);
                if (!s.attrStripPrefix.isEmpty()) w.fieldStr("attrStripPrefix", s.attrStripPrefix);
                if (!s.cacheId.isEmpty()) w.fieldStr("cacheId", s.cacheId);
                w.endObj();
            }
            w.endArr();
        }
        if (!n.customTemplateSources.isEmpty()) {
            w.key("customTemplateSources");
            w.beginArr();
            int cnt = 0;
            for (TemplateSourceLogic.TemplateSourceSpec ts : n.customTemplateSources) {
                if (ts == null || !ts.isValidCustom()) continue;
                if (cnt++ >= TemplateSourceLogic.MAX_CUSTOM_SOURCES) break;
                w.arrElem();
                w.beginObj();
                w.fieldStr("id", ts.id);
                w.fieldStr("name", ts.name);
                w.fieldStr("url", ts.url);
                w.endObj();
            }
            w.endArr();
        }
        w.endObj();
    }

    private static void writeGpuAndSystem(JsonWriter w, GpuAndSystemSettings g) {
        w.beginObj();
        if (g.hostGpuMode != null) w.fieldStr("hostGpuMode", GuestConfigLogic.normalizeHostGpuMode(g.hostGpuMode));
        if (g.zink != null) w.fieldBool("zink", g.zink);
        if (g.compatGlycin != null) w.fieldBool("compatGlycin", g.compatGlycin);
        if (g.compatSandbox != null) w.fieldBool("compatSandbox", g.compatSandbox);
        if (g.experimentalVgbm != null) w.fieldBool("experimentalVgbm", g.experimentalVgbm);
        if (g.allowDataControl != null) w.fieldBool("allowDataControl", g.allowDataControl);
        if (g.lang != null) w.fieldStr("lang", GuestConfigLogic.sanitizeLang(g.lang));
        if (g.vkIcd != null && !g.vkIcd.isEmpty()) {
            String icd = GuestConfigLogic.normalizeVkIcdSpec(g.vkIcd);
            if (icd != null && !icd.isEmpty()) w.fieldStr("vkIcd", icd);
        }
        if (g.binds != null && !g.binds.isEmpty()) {
            String cleanBinds = sanitizeBindLines(g.binds, null, null);
            if (!cleanBinds.isEmpty()) w.fieldStr("binds", cleanBinds);
        }
        w.endObj();
    }

    private static void writeInstanceContent(JsonWriter w, InstanceBundle ib, boolean includeBackupSensitive) {
        String name = sanitizeSingleLine(ib.name, 64);
        String desc = sanitizeShortText(ib.description, 500);
        if (!name.isEmpty()) w.fieldStr("name", name);
        if (!desc.isEmpty()) w.fieldStr("description", desc);
        w.fieldStr("baseProfile", ib.effectiveBaseProfile());

        w.key("packages");
        w.beginArr();
        Set<String> seenPkgs = new HashSet<>();
        int pkgCount = 0;
        for (PackageSpec p : ib.packages) {
            if (p == null || !p.isValid()) continue;
            if (!seenPkgs.add(p.sourceId + "#" + p.attr)) continue;
            if (pkgCount++ >= MAX_PACKAGES) break;
            w.arrElem();
            w.beginObj();
            w.fieldStr("sourceId", p.sourceId);
            w.fieldStr("attr", p.attr);
            if (p.allowUnfree) w.fieldBool("allowUnfree", true);
            w.endObj();
        }
        w.endArr();

        w.key("instance");
        w.beginObj();
        if (!name.isEmpty()) w.fieldStr("name", name);
        if (ib.fakeRoot != null) w.fieldBool("fakeRoot", ib.fakeRoot);
        String user = GuestConfigLogic.sanitizeUsername(ib.username);
        if (!user.isEmpty()) w.fieldStr("username", user);
        String sh = sanitizeShell(ib.shell);
        if (!sh.isEmpty()) w.fieldStr("shell", sh);
        String lg = GuestConfigLogic.sanitizeLang(ib.lang);
        if (!lg.isEmpty()) w.fieldStr("lang", lg);
        if (ib.zink != null) w.fieldBool("zink", ib.zink);
        String ggm = GuestConfigLogic.normalizeBundleGuestGpuMode(ib.guestGpuMode);
        if (!ggm.isEmpty()) w.fieldStr("guestGpuMode", ggm);
        if (ib.compatGlycin != null) w.fieldBool("compatGlycin", ib.compatGlycin);
        if (ib.compatSandbox != null) w.fieldBool("compatSandbox", ib.compatSandbox);
        int sc = ViewportLayoutLogic.clampScale120(ib.scale120);
        if (sc > 0) w.fieldInt("scale120", sc);
        String safeEnv = GuestConfigLogic.filterSafeExtraEnv(ib.extraEnv);
        if (!safeEnv.isEmpty()) w.fieldStr("extraEnv", safeEnv);
        String mid = sanitizeSingleLine(ib.mirrorId, 64);
        if (!mid.isEmpty()) w.fieldStr("mirrorId", mid);
        if (ib.sharedSsh != null) w.fieldBool("sharedSsh", ib.sharedSsh);
        if (includeBackupSensitive) {
            String px = GuestConfigLogic.normalizeProxySpec(ib.proxy);
            if (px != null && !px.isEmpty()) w.fieldStr("proxy", px);
            String cleanBinds = sanitizeBindLines(ib.binds, null, null);
            if (!cleanBinds.isEmpty()) w.fieldStr("binds", cleanBinds);
            String icd = GuestConfigLogic.normalizeVkIcdSpec(ib.vkIcd);
            if (icd != null && !icd.isEmpty()) w.fieldStr("vkIcd", icd);
        }
        w.endObj();

        w.key("appOverrides");
        w.beginObj();
        int ovCnt = 0;
        for (Map.Entry<String, AppOverrideSpec> e : ib.appOverrides.entrySet()) {
            String key = sanitizeSingleLine(e.getKey(), 200);
            AppOverrideSpec ov = e.getValue();
            if (key.isEmpty() || ov == null || ov.isEmpty()) continue;
            if (ovCnt++ >= MAX_OVERRIDES) break;
            w.key(key);
            w.beginObj();
            String args = sanitizeSingleLine(ov.extraArgs, 1024);
            if (!args.isEmpty()) w.fieldStr("extraArgs", args);
            String env = GuestConfigLogic.filterSafeExtraEnv(ov.extraEnv);
            if (!env.isEmpty()) w.fieldStr("extraEnv", env);
            if (ov.compatGlycin != null) w.fieldBool("compatGlycin", ov.compatGlycin);
            if (ov.compatSandbox != null) w.fieldBool("compatSandbox", ov.compatSandbox);
            int ovSc = ViewportLayoutLogic.clampScale120(ov.scale120);
            if (ovSc > 0) w.fieldInt("scale120", ovSc);
            String orient = ViewportLayoutLogic.normalizeOrientation(ov.orientation);
            if (!orient.isEmpty()) w.fieldStr("orientation", orient);
            String ime = ImePolicyLogic.normalizeImeModeOverride(ov.imeMode);
            if (!ime.isEmpty()) w.fieldStr("imeMode", ime);
            if (ov.disableAutoIme) w.fieldBool("disableAutoIme", true);
            String ap = ImePolicyLogic.normalizeAutoShowOverride(ov.imeAutoPopup);
            if (!ap.isEmpty()) w.fieldStr("imeAutoPopup", ap);
            String hkm = ImePolicyLogic.normalizeHwKbdModeOverride(ov.hwKbdMode);
            if (!hkm.isEmpty()) w.fieldStr("hwKbdMode", hkm);
            String hkas = ImePolicyLogic.normalizeAutoPopupOverride(ov.hwKbdAutoShow);
            if (!hkas.isEmpty()) w.fieldStr("hwKbdAutoShow", hkas);
            String fbm = ImePolicyLogic.normalizeFloatingBtnModeOverride(ov.floatingBtnMode);
            if (!fbm.isEmpty()) w.fieldStr("floatingBtnMode", fbm);
            String dp = ImePolicyLogic.normalizeDismissPolicyOverride(ov.imeDismissPolicy);
            if (!dp.isEmpty()) w.fieldStr("imeDismissPolicy", dp);
            String back = ViewportLayoutLogic.normalizeBackModeOverride(ov.backMode);
            if (!back.isEmpty()) w.fieldStr("backMode", back);
            String ws = ViewportLayoutLogic.normalizeWindowSize(ov.windowSize);
            if (!ws.isEmpty()) w.fieldStr("windowSize", ws);
            String rec = DesktopEntryLogic.normalizeRecipeOverride(ov.recipe);
            if (!rec.isEmpty()) w.fieldStr("recipe", rec);
            if (ov.hidden) w.fieldBool("hidden", true);
            w.endObj();
        }
        w.endObj();

        w.key("customApps");
        w.beginArr();
        Set<String> seenCa = new HashSet<>();
        int caCnt = 0;
        for (CustomAppSpec ca : ib.customApps) {
            if (ca == null || !ca.isValid() || !seenCa.add(ca.key)) continue;
            if (caCnt++ >= MAX_CUSTOM_APPS) break;
            w.arrElem();
            w.beginObj();
            w.fieldStr("key", ca.key);
            w.fieldStr("name", ca.name);
            w.fieldStr("exec", ca.exec);
            if (ca.terminal) w.fieldBool("terminal", true);
            if (!ca.workDir.isEmpty()) w.fieldStr("workDir", ca.workDir);
            w.endObj();
        }
        w.endArr();
    }

    /* ======================== STREAMING PARSER ======================== */

    public static ConfigBundle parseJson(String json) throws IOException {
        return parseJson(json, I18n.isChinese());
    }

    /**
     * Parses either a v1 {@code "oronix-config"} bundle ({@code kind: "instance"} or {@code "backup"})
     * or a raw standalone preset JSON (backward compatibility). Strictly validates size, schema,
     * and every field while hard-blocking dangerous environment variables and untrusted build flags.
     */
    public static ConfigBundle parseJson(String json, boolean preferChinese) throws IOException {
        if (json == null || json.trim().isEmpty()) {
            throw new IOException(I18n.t(S.setsec_backup_err_empty));
        }
        String src = json.startsWith("\uFEFF") ? json.substring(1) : json;
        byte[] bytes = src.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_BUNDLE_BYTES) {
            throw new IOException(I18n.t(S.setsec_backup_err_too_large));
        }

        try {
            return parseRoot(bytes, preferChinese);
        } catch (BundleFormatException e) {
            throw new IOException(e.getMessage(), e);
        } catch (IOException e) {
            throw new IOException(I18n.t(S.setsec_backup_err_invalid_json, e.getMessage()), e);
        }
    }

    private static final class BundleFormatException extends IOException {
        BundleFormatException(String message) { super(message); }
    }

    private static ConfigBundle parseRoot(byte[] bytes, boolean preferChinese) throws IOException {
        JsonStream js = new JsonStream(new ByteArrayInputStream(bytes));
        js.expect('{');

        boolean hasSchema = false;
        int schemaVer = -1;
        boolean hasFormat = false;
        String format = "";
        boolean hasKind = false;
        String kind = "";
        boolean hasPresetsArray = false;
        boolean hasGlobalSettings = false;
        boolean hasInstancesArray = false;
        boolean hasStandaloneFields = false;

        ConfigBundle bundle = new ConfigBundle();
        InstanceBundle topInstance = new InstanceBundle();
        String suggestedName = "";

        while (!js.tryConsume('}')) {
            String k = js.readString();
            js.expect(':');
            if ("schemaVersion".equals(k)) {
                hasSchema = true;
                schemaVer = readStrictInt(js);
            } else if ("format".equals(k)) {
                hasFormat = true;
                if (js.peekNonWs() == '"') format = js.readString().trim();
                else { js.skipValue(0); format = ""; }
            } else if ("kind".equals(k)) {
                hasKind = true;
                if (js.peekNonWs() == '"') kind = js.readString().trim();
                else { js.skipValue(0); kind = ""; }
            } else if ("exportedAtMs".equals(k)) {
                long ts = js.readLongOrSkip();
                if (ts > 0L) bundle.exportedAtMs = ts;
            } else if ("appVersion".equals(k) && js.peekNonWs() == '"') {
                bundle.appVersion = sanitizeSingleLine(js.readString(), 64);
            } else if ("presets".equals(k) && js.peekNonWs() == '[') {
                hasPresetsArray = true;
                js.skipValue(0);
            } else if ("globalSettings".equals(k) && js.peekNonWs() == '{') {
                hasGlobalSettings = true;
                readGlobalSettings(js, bundle.globalSettings, bundle.blockedWarnings);
            } else if ("instances".equals(k) && js.peekNonWs() == '[') {
                hasInstancesArray = true;
                readInstancesArray(js, bundle.instances, bundle.blockedWarnings, preferChinese);
            } else if ("name".equals(k)) {
                String val = sanitizeSingleLine(readLocalizedText(js, preferChinese), 64);
                if (!val.isEmpty()) topInstance.name = val;
            } else if ("suggestedName".equals(k) && js.peekNonWs() == '"') {
                suggestedName = sanitizeSingleLine(js.readString(), 64);
            } else if ("description".equals(k)) {
                topInstance.description = sanitizeShortText(readLocalizedText(js, preferChinese), 500);
            } else if ("baseProfile".equals(k) && js.peekNonWs() == '"') {
                String bp = TemplateLogic.parseOptionalBaseProfile(js.readString());
                if (!bp.isEmpty()) {
                    topInstance.baseProfile = bp;
                    hasStandaloneFields = true;
                }
            } else if ("guestGpuMode".equals(k) && js.peekNonWs() == '"') {
                String ggm = GuestConfigLogic.normalizeBundleGuestGpuMode(js.readString());
                if (!ggm.isEmpty()) {
                    topInstance.guestGpuMode = ggm;
                    hasStandaloneFields = true;
                }
            } else if ("packages".equals(k) && js.peekNonWs() == '[') {
                hasStandaloneFields = true;
                readPackages(js, topInstance.packages, topInstance.effectiveDisplayName(), bundle.blockedWarnings);
            } else if ("instance".equals(k) && js.peekNonWs() == '{') {
                hasStandaloneFields = true;
                readInstanceFields(js, topInstance, false, bundle.blockedWarnings);
            } else if ("appOverrides".equals(k) && js.peekNonWs() == '{') {
                hasStandaloneFields = true;
                readAppOverrides(js, topInstance.appOverrides, topInstance.effectiveDisplayName(), bundle.blockedWarnings);
            } else if ("customApps".equals(k) && js.peekNonWs() == '[') {
                hasStandaloneFields = true;
                readCustomApps(js, topInstance.customApps);
            } else {
                js.skipValue(0);
            }
            if (!js.tryConsume(',')) { js.expect('}'); break; }
        }
        if (js.peekNonWs() >= 0) {
            throw new IOException("trailing data after JSON object");
        }

        if (hasFormat) {
            if (!FORMAT_ID.equals(format)) {
                throw new BundleFormatException(I18n.t(S.setsec_backup_err_format));
            }
            if (!hasSchema || schemaVer != SCHEMA_VERSION) {
                throw new BundleFormatException(I18n.t(S.setsec_backup_err_schema, schemaVer));
            }
            if (!hasKind || (!KIND_INSTANCE.equals(kind) && !KIND_BACKUP.equals(kind))) {
                throw new BundleFormatException(I18n.t(S.setsec_backup_err_kind, kind));
            }
            bundle.format = FORMAT_ID;
            bundle.schemaVersion = SCHEMA_VERSION;
            bundle.kind = kind;
            if (KIND_INSTANCE.equals(kind)) {
                if (topInstance.name.isEmpty() && !suggestedName.isEmpty()) topInstance.name = suggestedName;
                /* Share bundles never carry machine-local proxy/binds/vkIcd. */
                topInstance.proxy = "";
                topInstance.binds = "";
                topInstance.vkIcd = "";
                if (!topInstance.hasAnythingToImport()) {
                    throw new BundleFormatException(I18n.t(S.setsec_backup_err_nothing));
                }
                bundle.instance = topInstance;
            } else {
                if (bundle.globalSettings.isEmpty() && bundle.instances.isEmpty()) {
                    throw new BundleFormatException(I18n.t(S.setsec_backup_err_nothing));
                }
            }
            return bundle;
        }

        /* Backward-compatible standalone raw preset JSON (no "format" field). */
        if (hasPresetsArray && !hasStandaloneFields) {
            throw new BundleFormatException(I18n.t(S.setsec_backup_err_catalog_not_bundle));
        }
        if (hasSchema && schemaVer != SCHEMA_VERSION) {
            throw new BundleFormatException(I18n.t(S.setsec_backup_err_schema, schemaVer));
        }
        if (hasStandaloneFields && topInstance.hasAnythingToImport()) {
            bundle.format = FORMAT_ID;
            bundle.schemaVersion = SCHEMA_VERSION;
            bundle.kind = KIND_INSTANCE;
            bundle.legacyRawPreset = true;
            if (topInstance.name.isEmpty() && !suggestedName.isEmpty()) topInstance.name = suggestedName;
            topInstance.proxy = "";
            topInstance.binds = "";
            topInstance.vkIcd = "";
            bundle.instance = topInstance;
            return bundle;
        }
        if ((hasGlobalSettings || hasInstancesArray)
                && (!bundle.globalSettings.isEmpty() || !bundle.instances.isEmpty())) {
            bundle.format = FORMAT_ID;
            bundle.schemaVersion = SCHEMA_VERSION;
            bundle.kind = KIND_BACKUP;
            return bundle;
        }
        throw new BundleFormatException(I18n.t(S.setsec_backup_err_nothing));
    }

    private static int readStrictInt(JsonStream js) throws IOException {
        int b = js.peekNonWs();
        if ((b >= '0' && b <= '9') || b == '-') {
            long v = js.readLongOrSkip();
            if (v >= Integer.MIN_VALUE && v <= Integer.MAX_VALUE) return (int) v;
            return -1;
        }
        js.skipValue(0);
        return -1;
    }

    private static Boolean readNullableBool(JsonStream js) throws IOException {
        int b = js.peekNonWs();
        if (b == 't' || b == 'f') return js.readBooleanOrSkip();
        js.skipValue(0);
        return null;
    }

    private static Float readNullableFloat(JsonStream js) throws IOException {
        int b = js.peekNonWs();
        if ((b >= '0' && b <= '9') || b == '-') {
            double d = js.readDoubleOrSkip();
            return Double.isFinite(d) ? (float) d : null;
        }
        js.skipValue(0);
        return null;
    }

    private static Integer readNullableInt(JsonStream js) throws IOException {
        int b = js.peekNonWs();
        if ((b >= '0' && b <= '9') || b == '-') {
            long v = js.readLongOrSkip();
            if (v >= Integer.MIN_VALUE && v <= Integer.MAX_VALUE) return (int) v;
            return null;
        }
        js.skipValue(0);
        return null;
    }

    private static String readLocalizedText(JsonStream js, boolean preferChinese) throws IOException {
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

    private static void readGlobalSettings(JsonStream js, GlobalSettings gs, List<String> blocked) throws IOException {
        js.expect('{');
        while (!js.tryConsume('}')) {
            String k = js.readString();
            js.expect(':');
            if ("displayAndInput".equals(k) && js.peekNonWs() == '{') {
                readDisplayAndInput(js, gs.displayAndInput);
            } else if ("networkAndMirrors".equals(k) && js.peekNonWs() == '{') {
                readNetworkAndMirrors(js, gs.networkAndMirrors);
            } else if ("networkSensitive".equals(k) && js.peekNonWs() == '{') {
                readNetworkSensitive(js, gs.networkAndMirrors);
            } else if ("gpuAndSystem".equals(k) && js.peekNonWs() == '{') {
                readGpuAndSystem(js, gs.gpuAndSystem, blocked);
            } else {
                js.skipValue(0);
            }
            if (!js.tryConsume(',')) { js.expect('}'); break; }
        }
    }

    private static void readDisplayAndInput(JsonStream js, DisplayAndInputSettings d) throws IOException {
        js.expect('{');
        while (!js.tryConsume('}')) {
            String k = js.readString();
            js.expect(':');
            if ("appLang".equals(k) && js.peekNonWs() == '"') d.appLang = I18n.normalizeConfiguredTag(js.readString());
            else if ("theme".equals(k) && js.peekNonWs() == '"') d.theme = normalizeTheme(js.readString());
            else if ("statusBarMode".equals(k) && js.peekNonWs() == '"') d.statusBarMode = ViewportLayoutLogic.normalizeStatusBarMode(js.readString());
            else if ("cutoutMaxDp".equals(k)) {
                Integer v = readNullableInt(js);
                if (v != null) d.cutoutMaxDp = ViewportLayoutLogic.normalizeCutoutMaxDp(v);
            } else if ("imeMode".equals(k) && js.peekNonWs() == '"') d.imeMode = ImePolicyLogic.normalizeImeMode(js.readString());
            else if ("imeAutoShow".equals(k) && js.peekNonWs() == '"') d.imeAutoShow = ImePolicyLogic.normalizeAutoShow(js.readString());
            else if ("imeAutoPopup".equals(k)) {
                /* Legacy boolean; an explicit imeAutoShow in the same bundle wins. */
                Boolean legacy = readNullableBool(js);
                if (legacy != null && d.imeAutoShow == null) {
                    d.imeAutoShow = ImePolicyLogic.migrateLegacyAutoShow(false, "", true, legacy);
                }
            }
            else if ("imeDismissPolicy".equals(k) && js.peekNonWs() == '"') d.imeDismissPolicy = ImePolicyLogic.normalizeDismissPolicy(js.readString());
            else if ("backMode".equals(k) && js.peekNonWs() == '"') d.backMode = ViewportLayoutLogic.normalizeBackMode(js.readString());
            else if ("hudEnabled".equals(k)) d.hudEnabled = readNullableBool(js);
            else if ("debugImeHud".equals(k)) d.debugImeHud = readNullableBool(js);
            else if ("debugImeOverlay".equals(k)) d.debugImeOverlay = readNullableBool(js);
            else if ("hudPosition".equals(k) && js.peekNonWs() == '"') d.hudPosition = HudLogic.normalizePosition(js.readString());
            else if ("extDisplayMode".equals(k) && js.peekNonWs() == '"') d.extDisplayMode = ExternalDisplayLogic.normalizeExtDisplayMode(js.readString());
            else if ("extAutoProject".equals(k)) d.extAutoProject = readNullableBool(js);
            else if ("extResolution".equals(k) && js.peekNonWs() == '"') d.extResolution = ExternalDisplayLogic.normalizeResMode(js.readString());
            else if ("extOledDim".equals(k)) d.extOledDim = readNullableBool(js);
            else if ("extModBarRight".equals(k)) d.extModBarRight = readNullableBool(js);
            else if ("extDockPos".equals(k) && js.peekNonWs() == '"') d.extDockPos = ExternalDisplayLogic.normalizeDockPos(js.readString());
            else if ("extHwKbdMode".equals(k) && js.peekNonWs() == '"') d.extHwKbdMode = ImePolicyLogic.normalizeHwKbdModeOverride(js.readString());
            else if ("localHwKbdMode".equals(k) && js.peekNonWs() == '"') d.localHwKbdMode = ExternalDisplayLogic.normalizeHwKbdMode(js.readString());
            else if ("hwKbdAutoShow".equals(k)) d.hwKbdAutoShow = readNullableBool(js);
            else if ("imeFloatingBtnMode".equals(k) && js.peekNonWs() == '"') d.imeFloatingBtnMode = ImePolicyLogic.normalizeFloatingBtnMode(js.readString());
            else if ("imeFloatingBtnTapAction".equals(k) && js.peekNonWs() == '"') d.imeFloatingBtnTapAction = ImePolicyLogic.normalizeFloatingBtnTapAction(js.readString());
            else if ("imeFloatingBtnLongPressAction".equals(k) && js.peekNonWs() == '"') d.imeFloatingBtnLongPressAction = ImePolicyLogic.normalizeFloatingBtnLongPressAction(js.readString());
            else if ("imeSwitchToast".equals(k)) d.imeSwitchToast = readNullableBool(js);
            else if ("localHwKbdImeWindow".equals(k) && js.peekNonWs() == '"') d.localHwKbdImeWindow = ImePolicyLogic.normalizeHwKbdImeWindowMode(js.readString());
            else if ("fileDialogMode".equals(k) && js.peekNonWs() == '"') d.fileDialogMode = ExternalDisplayLogic.normalizeFileDialogMode(js.readString());
            else if ("castCodec".equals(k) && js.peekNonWs() == '"') d.castCodec = CastProtocolLogic.normalizeCodecPref(js.readString());
            else if ("castResCap".equals(k) && js.peekNonWs() == '"') d.castResCap = CastAtlasLogic.normalizeResCap(js.readString());
            else if ("touchMode".equals(k) && js.peekNonWs() == '"') d.touchMode = normalizeTouchMode(js.readString());
            else if ("trackpadSensitivity".equals(k)) {
                Float f = readNullableFloat(js);
                if (f != null) d.trackpadSensitivity = clampTrackpadSensitivity(f);
            } else if ("trackpadNaturalScroll".equals(k)) d.trackpadNaturalScroll = readNullableBool(js);
            else if ("trackpadTapClick".equals(k)) d.trackpadTapClick = readNullableBool(js);
            else if ("modRailEnabled".equals(k)) d.modRailEnabled = readNullableBool(js);
            else if ("modRailRight".equals(k)) d.modRailRight = readNullableBool(js);
            else if ("modRailY".equals(k)) {
                Float f = readNullableFloat(js);
                if (f != null) d.modRailY = clampUnit(f, 0.5f);
            } else if ("threeFingerMmb".equals(k)) d.threeFingerMmb = readNullableBool(js);
            else if ("keybindings".equals(k) && js.peekNonWs() == '"') {
                d.keybindings = KeybindingLogic.Config.decode(js.readString()).encode();
            } else if ("keyBridgeScope".equals(k) && js.peekNonWs() == '"') d.keyBridgeScope = KeyBridgeLogic.normalizeScope(js.readString());
            else if ("gamepadEnabled".equals(k)) d.gamepadEnabled = readNullableBool(js);
            else if ("gamepadRumbleEnabled".equals(k)) d.gamepadRumbleEnabled = readNullableBool(js);
            else if ("audioFocusPolicy".equals(k) && js.peekNonWs() == '"') d.audioFocusPolicy = AudioFocusLogic.normalizePolicy(js.readString());
            else if ("micEnabled".equals(k)) d.micEnabled = readNullableBool(js);
            else if ("micPreset".equals(k) && js.peekNonWs() == '"') d.micPreset = AudioFocusLogic.normalizeMicPreset(js.readString());
            else if ("extTabletMode".equals(k) && js.peekNonWs() == '"') d.extTabletMode = GraphicsTabletLogic.normalizeMode(js.readString());
            else if ("extTabletProportions".equals(k)) d.extTabletProportions = readNullableBool(js);
            else if ("extTabletAreaScale".equals(k)) {
                Float f = readNullableFloat(js);
                if (f != null) d.extTabletAreaScale = GraphicsTabletLogic.clampAreaScale(f);
            } else if ("extTabletCursorStyle".equals(k) && js.peekNonWs() == '"') d.extTabletCursorStyle = GraphicsTabletLogic.normalizeCursorStyle(js.readString());
            else if ("extTabletLeftHanded".equals(k)) d.extTabletLeftHanded = readNullableBool(js);
            else if ("extTabletHideDock".equals(k)) d.extTabletHideDock = readNullableBool(js);
            else if ("keepCpuAwake".equals(k)) d.keepCpuAwake = readNullableBool(js);
            else js.skipValue(0);
            if (!js.tryConsume(',')) { js.expect('}'); break; }
        }
    }

    private static void readNetworkAndMirrors(JsonStream js, NetworkAndMirrorsSettings n) throws IOException {
        js.expect('{');
        while (!js.tryConsume('}')) {
            String k = js.readString();
            js.expect(':');
            if ("mirror".equals(k) && js.peekNonWs() == '"') n.mirror = sanitizeSingleLine(js.readString(), 64);
            else if ("syncMirrors".equals(k)) n.syncMirrors = readNullableBool(js);
            else if ("githubMirrorMode".equals(k) && js.peekNonWs() == '"') n.githubMirrorMode = normalizeGithubMirrorMode(js.readString());
            else if ("githubCustomMirror".equals(k) && js.peekNonWs() == '"') n.githubCustomMirror = MirrorLogic.normalizeUrl(js.readString());
            else if ("userAgent".equals(k) && js.peekNonWs() == '"') n.userAgent = MirrorLogic.sanitizeHeaderValue(js.readString());
            else if ("autoCheckUpdates".equals(k)) n.autoCheckUpdates = readNullableBool(js);
            else if ("updatesWifiOnly".equals(k)) n.updatesWifiOnly = readNullableBool(js);
            else if ("proxy".equals(k) && js.peekNonWs() == '"') {
                String px = GuestConfigLogic.normalizeProxySpec(js.readString());
                if (px != null) n.proxy = px;
            } else if ("customMirrors".equals(k) && js.peekNonWs() == '[') {
                readCustomMirrors(js, n.customMirrors);
            } else if ("extraCaches".equals(k) && js.peekNonWs() == '[') {
                readExtraCaches(js, n.extraCaches);
            } else if ("customSources".equals(k) && js.peekNonWs() == '[') {
                readCustomSources(js, n.customSources);
            } else if ("customTemplateSources".equals(k) && js.peekNonWs() == '[') {
                readCustomTemplateSources(js, n.customTemplateSources);
            } else if ("castAllowRemoteProxy".equals(k)) {
                n.castAllowRemoteProxy = readNullableBool(js);
            } else if ("castAllowLanHttp".equals(k)) {
                n.castAllowLanHttp = readNullableBool(js);
            } else if ("castAllowLanLauncher".equals(k)) {
                n.castAllowLanLauncher = readNullableBool(js);
            } else {
                js.skipValue(0);
            }
            if (!js.tryConsume(',')) { js.expect('}'); break; }
        }
    }

    private static void readNetworkSensitive(JsonStream js, NetworkAndMirrorsSettings n) throws IOException {
        js.expect('{');
        while (!js.tryConsume('}')) {
            String k = js.readString();
            js.expect(':');
            if ("castAllowRemoteProxy".equals(k)) n.castAllowRemoteProxy = readNullableBool(js);
            else if ("castAllowLanHttp".equals(k)) n.castAllowLanHttp = readNullableBool(js);
            else if ("castAllowLanLauncher".equals(k)) n.castAllowLanLauncher = readNullableBool(js);
            else js.skipValue(0);
            if (!js.tryConsume(',')) { js.expect('}'); break; }
        }
    }

    private static void readCustomMirrors(JsonStream js, List<MirrorLogic.MirrorSpec> out) throws IOException {
        js.expect('[');
        Set<String> seen = new HashSet<>();
        while (!js.tryConsume(']')) {
            if (js.peekNonWs() == '{' && out.size() < MAX_CUSTOM_MIRRORS) {
                js.expect('{');
                String id = "", name = "", baseUrl = "", alpine = "", nix = "";
                while (!js.tryConsume('}')) {
                    String k = js.readString();
                    js.expect(':');
                    if ("id".equals(k) && js.peekNonWs() == '"') id = sanitizeSingleLine(js.readString(), 64);
                    else if ("name".equals(k) && js.peekNonWs() == '"') name = sanitizeSingleLine(js.readString(), 128);
                    else if ("baseUrl".equals(k) && js.peekNonWs() == '"') baseUrl = js.readString();
                    else if ("alpine".equals(k) && js.peekNonWs() == '"') alpine = js.readString();
                    else if ("nix".equals(k) && js.peekNonWs() == '"') nix = js.readString();
                    else js.skipValue(0);
                    if (!js.tryConsume(',')) { js.expect('}'); break; }
                }
                MirrorLogic.MirrorSpec m = new MirrorLogic.MirrorSpec(id, name, baseUrl, alpine, nix, false);
                if (!m.id.isEmpty() && !MirrorLogic.isBuiltinId(m.id) && m.hasAnyUrl() && seen.add(m.id)) {
                    out.add(m);
                }
            } else {
                js.skipValue(0);
            }
            if (!js.tryConsume(',')) { js.expect(']'); break; }
        }
    }

    private static void readExtraCaches(JsonStream js, List<MirrorLogic.ExtraCacheSpec> out) throws IOException {
        js.expect('[');
        Set<String> seen = new HashSet<>();
        while (!js.tryConsume(']')) {
            if (js.peekNonWs() == '{' && out.size() < MAX_EXTRA_CACHES) {
                js.expect('{');
                String id = "", name = "", url = "", publicKey = "";
                int priority = 0;
                boolean enabled = true;
                while (!js.tryConsume('}')) {
                    String k = js.readString();
                    js.expect(':');
                    if ("id".equals(k) && js.peekNonWs() == '"') id = sanitizeSingleLine(js.readString(), 64);
                    else if ("name".equals(k) && js.peekNonWs() == '"') name = sanitizeSingleLine(js.readString(), 128);
                    else if ("url".equals(k) && js.peekNonWs() == '"') url = js.readString();
                    else if ("publicKey".equals(k) && js.peekNonWs() == '"') publicKey = js.readString();
                    else if ("priority".equals(k)) priority = (int) js.readLongOrSkip();
                    else if ("enabled".equals(k)) enabled = js.readBooleanOrSkip();
                    else js.skipValue(0);
                    if (!js.tryConsume(',')) { js.expect('}'); break; }
                }
                if (id.isEmpty() || !seen.add(id)) {
                    /* skip invalid or duplicate */
                } else if (MirrorLogic.isBuiltinExtraCacheId(id)) {
                    /* Built-in caches keep their pinned official URL & public key; only toggle/priority are portable. */
                    MirrorLogic.ExtraCacheSpec b = MirrorLogic.BUILTIN_HONKAI_CACHE;
                    out.add(new MirrorLogic.ExtraCacheSpec(b.id, b.name, b.url, b.publicKey, priority, enabled, true));
                } else {
                    String cleanKey = MirrorLogic.isValidPublicKey(publicKey) ? publicKey.trim() : "";
                    MirrorLogic.ExtraCacheSpec c = new MirrorLogic.ExtraCacheSpec(id, name, url, cleanKey, priority, enabled, false);
                    if (!c.url.isEmpty()) out.add(c);
                }
            } else {
                js.skipValue(0);
            }
            if (!js.tryConsume(',')) { js.expect(']'); break; }
        }
    }

    private static void readCustomSources(JsonStream js, List<NixStoreLogic.SourceSpec> out) throws IOException {
        js.expect('[');
        Set<String> seen = new HashSet<>();
        while (!js.tryConsume(']')) {
            if (js.peekNonWs() == '{' && out.size() < MAX_CUSTOM_SOURCES) {
                js.expect('{');
                String id = "", name = "", flakeUrl = "", indexUrl = "", strip = "", cacheId = "";
                while (!js.tryConsume('}')) {
                    String k = js.readString();
                    js.expect(':');
                    if ("id".equals(k) && js.peekNonWs() == '"') id = js.readString().trim();
                    else if ("name".equals(k) && js.peekNonWs() == '"') name = sanitizeSingleLine(js.readString(), 128);
                    else if ("flakeUrl".equals(k) && js.peekNonWs() == '"') flakeUrl = js.readString();
                    else if ("indexUrl".equals(k) && js.peekNonWs() == '"') indexUrl = js.readString();
                    else if ("attrStripPrefix".equals(k) && js.peekNonWs() == '"') strip = sanitizeSingleLine(js.readString(), 128);
                    else if ("cacheId".equals(k) && js.peekNonWs() == '"') cacheId = sanitizeSingleLine(js.readString(), 64);
                    else js.skipValue(0);
                    if (!js.tryConsume(',')) { js.expect('}'); break; }
                }
                if (NixStoreLogic.isValidSourceId(id) && !NixStoreLogic.isBuiltinSourceId(id) && seen.add(id)) {
                    NixStoreLogic.SourceSpec sp = new NixStoreLogic.SourceSpec(
                        id, name, NixStoreLogic.SOURCE_TYPE_FLAKE, flakeUrl, indexUrl, strip, cacheId, false);
                    if (!sp.flakeUrl.isEmpty()) out.add(sp);
                }
            } else {
                js.skipValue(0);
            }
            if (!js.tryConsume(',')) { js.expect(']'); break; }
        }
    }

    private static void readCustomTemplateSources(JsonStream js, List<TemplateSourceLogic.TemplateSourceSpec> out) throws IOException {
        js.expect('[');
        Set<String> seenIds = new HashSet<>();
        Set<String> seenUrls = new HashSet<>();
        while (!js.tryConsume(']')) {
            if (js.peekNonWs() == '{' && out.size() < TemplateSourceLogic.MAX_CUSTOM_SOURCES) {
                js.expect('{');
                String id = "", name = "", url = "";
                while (!js.tryConsume('}')) {
                    String k = js.readString();
                    js.expect(':');
                    if ("id".equals(k) && js.peekNonWs() == '"') id = js.readString().trim();
                    else if ("name".equals(k) && js.peekNonWs() == '"') name = js.readString();
                    else if ("url".equals(k) && js.peekNonWs() == '"') url = js.readString();
                    else js.skipValue(0);
                    if (!js.tryConsume(',')) { js.expect('}'); break; }
                }
                TemplateSourceLogic.TemplateSourceSpec ts = new TemplateSourceLogic.TemplateSourceSpec(id, name, url, false);
                if (ts.isValidCustom() && !TemplateLogic.CATALOG_URL.equals(ts.url)
                        && seenIds.add(ts.id) && seenUrls.add(ts.url)) {
                    out.add(ts);
                }
            } else {
                js.skipValue(0);
            }
            if (!js.tryConsume(',')) { js.expect(']'); break; }
        }
    }

    private static void readGpuAndSystem(JsonStream js, GpuAndSystemSettings g, List<String> blocked) throws IOException {
        js.expect('{');
        while (!js.tryConsume('}')) {
            String k = js.readString();
            js.expect(':');
            if ("hostGpuMode".equals(k) && js.peekNonWs() == '"') g.hostGpuMode = GuestConfigLogic.normalizeHostGpuMode(js.readString());
            else if ("zink".equals(k)) g.zink = readNullableBool(js);
            else if ("compatGlycin".equals(k)) g.compatGlycin = readNullableBool(js);
            else if ("compatSandbox".equals(k)) g.compatSandbox = readNullableBool(js);
            else if ("experimentalVgbm".equals(k)) g.experimentalVgbm = readNullableBool(js);
            else if ("allowDataControl".equals(k)) g.allowDataControl = readNullableBool(js);
            else if ("lang".equals(k) && js.peekNonWs() == '"') g.lang = GuestConfigLogic.sanitizeLang(js.readString());
            else if ("vkIcd".equals(k) && js.peekNonWs() == '"') {
                String icd = GuestConfigLogic.normalizeVkIcdSpec(js.readString());
                if (icd != null) g.vkIcd = icd;
            } else if ("binds".equals(k) && js.peekNonWs() == '"') {
                g.binds = sanitizeBindLines(js.readString(), "globalSettings.binds", blocked);
            } else {
                js.skipValue(0);
            }
            if (!js.tryConsume(',')) { js.expect('}'); break; }
        }
    }

    private static void readInstancesArray(JsonStream js, List<InstanceBundle> out,
                                           List<String> blocked, boolean preferChinese) throws IOException {
        js.expect('[');
        while (!js.tryConsume(']')) {
            if (js.peekNonWs() == '{' && out.size() < MAX_INSTANCES) {
                InstanceBundle ib = readInstanceBundleObj(js, true, blocked, preferChinese);
                if (ib != null && ib.hasAnythingToImport()) out.add(ib);
            } else {
                js.skipValue(0);
            }
            if (!js.tryConsume(',')) { js.expect(']'); break; }
        }
    }

    private static InstanceBundle readInstanceBundleObj(JsonStream js, boolean allowSensitiveInstFields,
                                                        List<String> blocked, boolean preferChinese) throws IOException {
        js.expect('{');
        InstanceBundle ib = new InstanceBundle();
        while (!js.tryConsume('}')) {
            String k = js.readString();
            js.expect(':');
            if ("name".equals(k)) {
                String val = sanitizeSingleLine(readLocalizedText(js, preferChinese), 64);
                if (!val.isEmpty()) ib.name = val;
            } else if ("description".equals(k)) {
                ib.description = sanitizeShortText(readLocalizedText(js, preferChinese), 500);
            } else if ("baseProfile".equals(k) && js.peekNonWs() == '"') {
                String bp = TemplateLogic.parseOptionalBaseProfile(js.readString());
                if (!bp.isEmpty()) ib.baseProfile = bp;
            } else if ("guestGpuMode".equals(k) && js.peekNonWs() == '"') {
                String ggm = GuestConfigLogic.normalizeBundleGuestGpuMode(js.readString());
                if (!ggm.isEmpty()) ib.guestGpuMode = ggm;
            } else if ("packages".equals(k) && js.peekNonWs() == '[') {
                readPackages(js, ib.packages, ib.effectiveDisplayName(), blocked);
            } else if ("instance".equals(k) && js.peekNonWs() == '{') {
                readInstanceFields(js, ib, allowSensitiveInstFields, blocked);
            } else if ("appOverrides".equals(k) && js.peekNonWs() == '{') {
                readAppOverrides(js, ib.appOverrides, ib.effectiveDisplayName(), blocked);
            } else if ("customApps".equals(k) && js.peekNonWs() == '[') {
                readCustomApps(js, ib.customApps);
            } else {
                js.skipValue(0);
            }
            if (!js.tryConsume(',')) { js.expect('}'); break; }
        }
        return ib;
    }

    private static void readInstanceFields(JsonStream js, InstanceBundle ib,
                                           boolean allowSensitiveInstFields, List<String> blocked) throws IOException {
        js.expect('{');
        while (!js.tryConsume('}')) {
            String k = js.readString();
            js.expect(':');
            if ("name".equals(k) && js.peekNonWs() == '"') {
                String nm = sanitizeSingleLine(js.readString(), 64);
                if (!nm.isEmpty()) ib.name = nm;
            } else if ("baseProfile".equals(k) && js.peekNonWs() == '"') {
                String bp = TemplateLogic.parseOptionalBaseProfile(js.readString());
                if (!bp.isEmpty()) ib.baseProfile = bp;
            } else if ("fakeRoot".equals(k)) {
                ib.fakeRoot = readNullableBool(js);
            } else if ("username".equals(k) && js.peekNonWs() == '"') {
                ib.username = GuestConfigLogic.sanitizeUsername(js.readString());
            } else if ("shell".equals(k) && js.peekNonWs() == '"') {
                ib.shell = sanitizeShell(js.readString());
            } else if ("lang".equals(k) && js.peekNonWs() == '"') {
                ib.lang = GuestConfigLogic.sanitizeLang(js.readString());
            } else if ("zink".equals(k)) {
                ib.zink = readNullableBool(js);
            } else if ("guestGpuMode".equals(k) && js.peekNonWs() == '"') {
                String ggm = GuestConfigLogic.normalizeBundleGuestGpuMode(js.readString());
                if (!ggm.isEmpty()) ib.guestGpuMode = ggm;
            } else if ("compatGlycin".equals(k)) {
                ib.compatGlycin = readNullableBool(js);
            } else if ("compatSandbox".equals(k)) {
                ib.compatSandbox = readNullableBool(js);
            } else if ("scale120".equals(k)) {
                ib.scale120 = ViewportLayoutLogic.clampScale120((int) js.readLongOrSkip());
            } else if ("extraEnv".equals(k) && js.peekNonWs() == '"') {
                ib.extraEnv = filterAndRecordEnv(js.readString(), ib.effectiveDisplayName() + ".extraEnv", blocked);
            } else if ("mirrorId".equals(k) && js.peekNonWs() == '"') {
                ib.mirrorId = sanitizeSingleLine(js.readString(), 64);
            } else if ("sharedSsh".equals(k)) {
                ib.sharedSsh = readNullableBool(js);
            } else if ("proxy".equals(k) && js.peekNonWs() == '"') {
                String raw = js.readString();
                if (allowSensitiveInstFields) {
                    String px = GuestConfigLogic.normalizeProxySpec(raw);
                    if (px != null) ib.proxy = px;
                }
            } else if ("binds".equals(k) && js.peekNonWs() == '"') {
                String raw = js.readString();
                if (allowSensitiveInstFields) {
                    ib.binds = sanitizeBindLines(raw, ib.effectiveDisplayName() + ".binds", blocked);
                }
            } else if ("vkIcd".equals(k) && js.peekNonWs() == '"') {
                String raw = js.readString();
                if (allowSensitiveInstFields) {
                    String icd = GuestConfigLogic.normalizeVkIcdSpec(raw);
                    if (icd != null) ib.vkIcd = icd;
                }
            } else {
                js.skipValue(0);
            }
            if (!js.tryConsume(',')) { js.expect('}'); break; }
        }
    }

    private static void readPackages(JsonStream js, List<PackageSpec> out,
                                     String instLabel, List<String> blocked) throws IOException {
        js.expect('[');
        Set<String> seen = new HashSet<>();
        while (!js.tryConsume(']')) {
            if (js.peekNonWs() == '{' && out.size() < MAX_PACKAGES) {
                js.expect('{');
                String sid = NixStoreLogic.DEFAULT_SOURCE_ID;
                String attr = "";
                boolean unfree = false;
                boolean jsonRequestedLocalBuild = false;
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
                        jsonRequestedLocalBuild = js.readBooleanOrSkip();
                    } else {
                        js.skipValue(0);
                    }
                    if (!js.tryConsume(',')) { js.expect('}'); break; }
                }
                PackageSpec pkg = new PackageSpec(sid, attr, unfree);
                if (jsonRequestedLocalBuild) {
                    boolean trusted = NixStoreLogic.ORONIX_PACKAGES_SOURCE_ID.equals(pkg.sourceId)
                        && NixStoreLogic.isTrustedOronixGlueAttr(pkg.attr);
                    if (!trusted && blocked != null) {
                        String pkgName = !pkg.attr.isEmpty() ? pkg.attr : "(unknown)";
                        blocked.add(instLabel + ".packages[" + pkgName + "]: allowLocalBuild=true (ignored)");
                    }
                }
                if (pkg.isValid() && seen.add(pkg.sourceId + "#" + pkg.attr)) {
                    out.add(pkg);
                }
            } else {
                js.skipValue(0);
            }
            if (!js.tryConsume(',')) { js.expect(']'); break; }
        }
    }

    private static void readAppOverrides(JsonStream js, Map<String, AppOverrideSpec> out,
                                         String instLabel, List<String> blocked) throws IOException {
        js.expect('{');
        while (!js.tryConsume('}')) {
            String appKey = sanitizeSingleLine(js.readString(), 200);
            js.expect(':');
            if (!appKey.isEmpty() && out.size() < MAX_OVERRIDES && js.peekNonWs() == '{') {
                js.expect('{');
                AppOverrideSpec ov = new AppOverrideSpec();
                while (!js.tryConsume('}')) {
                    String fk = js.readString();
                    js.expect(':');
                    if ("extraArgs".equals(fk) && js.peekNonWs() == '"') {
                        ov.extraArgs = sanitizeSingleLine(js.readString(), 1024);
                    } else if ("extraEnv".equals(fk) && js.peekNonWs() == '"') {
                        ov.extraEnv = filterAndRecordEnv(
                            js.readString(), instLabel + ".appOverrides[" + appKey + "]", blocked);
                    } else if ("compatGlycin".equals(fk)) {
                        ov.compatGlycin = readNullableBool(js);
                    } else if ("compatSandbox".equals(fk)) {
                        ov.compatSandbox = readNullableBool(js);
                    } else if ("scale120".equals(fk)) {
                        ov.scale120 = ViewportLayoutLogic.clampScale120((int) js.readLongOrSkip());
                    } else if ("orientation".equals(fk) && js.peekNonWs() == '"') {
                        ov.orientation = ViewportLayoutLogic.normalizeOrientation(js.readString());
                    } else if ("imeMode".equals(fk) && js.peekNonWs() == '"') {
                        ov.imeMode = ImePolicyLogic.normalizeImeModeOverride(js.readString());
                    } else if ("disableAutoIme".equals(fk)) {
                        ov.disableAutoIme = js.readBooleanOrSkip();
                    } else if ("imeAutoPopup".equals(fk) && js.peekNonWs() == '"') {
                        ov.imeAutoPopup = ImePolicyLogic.normalizeAutoShowOverride(js.readString());
                    } else if ("hwKbdMode".equals(fk) && js.peekNonWs() == '"') {
                        ov.hwKbdMode = ImePolicyLogic.normalizeHwKbdModeOverride(js.readString());
                    } else if ("hwKbdAutoShow".equals(fk) && js.peekNonWs() == '"') {
                        ov.hwKbdAutoShow = ImePolicyLogic.normalizeAutoPopupOverride(js.readString());
                    } else if ("floatingBtnMode".equals(fk) && js.peekNonWs() == '"') {
                        ov.floatingBtnMode = ImePolicyLogic.normalizeFloatingBtnModeOverride(js.readString());
                    } else if ("hwKbdImeWindowMode".equals(fk) && js.peekNonWs() == '"') {
                        String leg = js.readString();
                        ov.hwKbdAutoShow = ImePolicyLogic.migrateLegacyAppHwKbdAutoShow(ov.hwKbdAutoShow, leg);
                        ov.floatingBtnMode = ImePolicyLogic.migrateLegacyAppFloatingBtnMode(ov.floatingBtnMode, leg);
                    } else if ("imeDismissPolicy".equals(fk) && js.peekNonWs() == '"') {
                        ov.imeDismissPolicy = ImePolicyLogic.normalizeDismissPolicyOverride(js.readString());
                    } else if ("backMode".equals(fk) && js.peekNonWs() == '"') {
                        ov.backMode = ViewportLayoutLogic.normalizeBackModeOverride(js.readString());
                    } else if ("windowSize".equals(fk) && js.peekNonWs() == '"') {
                        ov.windowSize = ViewportLayoutLogic.normalizeWindowSize(js.readString());
                    } else if ("recipe".equals(fk) && js.peekNonWs() == '"') {
                        ov.recipe = DesktopEntryLogic.normalizeRecipeOverride(js.readString());
                    } else if ("hidden".equals(fk)) {
                        ov.hidden = js.readBooleanOrSkip();
                    } else {
                        js.skipValue(0);
                    }
                    if (!js.tryConsume(',')) { js.expect('}'); break; }
                }
                if (!ov.isEmpty()) out.put(appKey, ov);
            } else {
                js.skipValue(0);
            }
            if (!js.tryConsume(',')) { js.expect('}'); break; }
        }
    }

    private static void readCustomApps(JsonStream js, List<CustomAppSpec> out) throws IOException {
        js.expect('[');
        Set<String> seen = new HashSet<>();
        while (!js.tryConsume(']')) {
            if (js.peekNonWs() == '{' && out.size() < MAX_CUSTOM_APPS) {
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
                CustomAppSpec ca = new CustomAppSpec(key, name, exec, terminal, workDir);
                if (ca.isValid() && seen.add(ca.key)) out.add(ca);
            } else {
                js.skipValue(0);
            }
            if (!js.tryConsume(',')) { js.expect(']'); break; }
        }
    }

    /* ======================== SECURITY INSPECTION ======================== */

    public static ImportRiskReport inspectRisks(ConfigBundle bundle) {
        List<String> blocked = new ArrayList<>();
        List<String> customApps = new ArrayList<>();
        List<String> envAndArgs = new ArrayList<>();
        List<String> netAndSources = new ArrayList<>();
        List<String> bindsAndIcd = new ArrayList<>();
        List<String> nonBuiltinPkgs = new ArrayList<>();

        if (bundle == null) {
            return new ImportRiskReport(blocked, customApps, envAndArgs, netAndSources, bindsAndIcd, nonBuiltinPkgs);
        }
        blocked.addAll(bundle.blockedWarnings);

        if (bundle.isBackup()) {
            NetworkAndMirrorsSettings net = bundle.globalSettings.networkAndMirrors;
            if (net.proxy != null && !net.proxy.isEmpty()) {
                netAndSources.add("[Global] proxy: " + net.proxy);
            }
            for (MirrorLogic.MirrorSpec m : net.customMirrors) {
                if (m == null) continue;
                String url = !m.baseUrl.isEmpty() ? m.baseUrl : (!m.nix.isEmpty() ? m.nix : m.alpine);
                netAndSources.add("[Global] mirror " + m.name + " (" + m.id + "): " + url);
            }
            for (MirrorLogic.ExtraCacheSpec c : net.extraCaches) {
                if (c == null || MirrorLogic.isBuiltinExtraCacheId(c.id)) continue;
                String keyPart = !c.publicKey.isEmpty() ? (" [" + c.publicKey + "]") : "";
                netAndSources.add("[Global] cache " + c.displayName() + ": " + c.url + keyPart);
            }
            for (NixStoreLogic.SourceSpec s : net.customSources) {
                if (s == null || s.builtin) continue;
                netAndSources.add("[Global] source " + s.name + " (" + s.id + "): " + s.flakeUrl);
            }
            for (TemplateSourceLogic.TemplateSourceSpec ts : net.customTemplateSources) {
                if (ts == null || !ts.isValidCustom()) continue;
                netAndSources.add("[Global] template source " + ts.name + " (" + ts.id + "): " + ts.url);
            }
            if (Boolean.TRUE.equals(net.castAllowRemoteProxy)) {
                netAndSources.add("[Global] Aquicast: castAllowRemoteProxy=true");
            }
            if (Boolean.TRUE.equals(net.castAllowLanHttp)) {
                netAndSources.add("[Global] Aquicast: castAllowLanHttp=true");
            }
            if (Boolean.TRUE.equals(net.castAllowLanLauncher)) {
                netAndSources.add("[Global] Aquicast: castAllowLanLauncher=true");
            }

            GpuAndSystemSettings gpu = bundle.globalSettings.gpuAndSystem;
            if (gpu.binds != null && !gpu.binds.isEmpty()) {
                for (GuestConfigLogic.BindEntry b : GuestConfigLogic.parseBindEntries(gpu.binds)) {
                    bindsAndIcd.add("[Global] bind: " + b.host + ":" + b.guest);
                }
            }
            if (gpu.vkIcd != null && !gpu.vkIcd.isEmpty()) {
                bindsAndIcd.add("[Global] vkIcd: " + gpu.vkIcd);
            }
        }

        for (InstanceBundle ib : bundle.allInstances()) {
            if (ib == null) continue;
            String label = "[" + ib.effectiveDisplayName() + "]";

            for (CustomAppSpec ca : ib.customApps) {
                if (ca == null || !ca.isValid()) continue;
                String wd = !ca.workDir.isEmpty() ? (" (cwd=" + ca.workDir + ")") : "";
                customApps.add(label + " " + ca.name + ": " + ca.exec + wd);
            }

            String safeInstEnv = GuestConfigLogic.filterSafeExtraEnv(ib.extraEnv);
            if (!safeInstEnv.isEmpty()) {
                for (String line : safeInstEnv.split("\\r?\\n")) {
                    String t = line.trim();
                    if (!t.isEmpty()) envAndArgs.add(label + " extraEnv: " + t);
                }
            }
            for (Map.Entry<String, AppOverrideSpec> e : ib.appOverrides.entrySet()) {
                String appKey = e.getKey();
                AppOverrideSpec ov = e.getValue();
                if (ov == null) continue;
                if (ov.extraArgs != null && !ov.extraArgs.trim().isEmpty()) {
                    envAndArgs.add(label + " " + appKey + " extraArgs: " + ov.extraArgs.trim());
                }
                String safeAppEnv = GuestConfigLogic.filterSafeExtraEnv(ov.extraEnv);
                if (!safeAppEnv.isEmpty()) {
                    for (String line : safeAppEnv.split("\\r?\\n")) {
                        String t = line.trim();
                        if (!t.isEmpty()) envAndArgs.add(label + " " + appKey + " extraEnv: " + t);
                    }
                }
            }

            if (ib.proxy != null && !ib.proxy.isEmpty()) {
                netAndSources.add(label + " proxy: " + ib.proxy);
            }
            if (ib.binds != null && !ib.binds.isEmpty()) {
                for (GuestConfigLogic.BindEntry b : GuestConfigLogic.parseBindEntries(ib.binds)) {
                    bindsAndIcd.add(label + " bind: " + b.host + ":" + b.guest);
                }
            }
            if (ib.vkIcd != null && !ib.vkIcd.isEmpty()) {
                bindsAndIcd.add(label + " vkIcd: " + ib.vkIcd);
            }

            for (PackageSpec pkg : ib.packages) {
                if (pkg != null && pkg.isValid() && !pkg.isBuiltinSource()) {
                    nonBuiltinPkgs.add(label + " " + pkg.sourceId + "#" + pkg.attr);
                }
            }
        }

        return new ImportRiskReport(blocked, customApps, envAndArgs, netAndSources, bindsAndIcd, nonBuiltinPkgs);
    }

    /* ======================== CONVERSION TO TemplateSpec ======================== */

    /**
     * Converts an {@link InstanceBundle} into a {@link TemplateLogic.TemplateSpec} ready for
     * {@link TemplateApplyHelper#applyWithResult}, respecting the user's {@link ImportOptions}.
     * Always re-applies {@link GuestConfigLogic#filterSafeExtraEnv} and never trusts JSON
     * {@code allowLocalBuild} flags (only official {@code oronix-packages} glue attrs qualify).
     */
    public static TemplateLogic.TemplateSpec toTemplateSpec(InstanceBundle ib, ImportOptions opts) {
        return toTemplateSpec(ib, opts, null);
    }

    public static TemplateLogic.TemplateSpec toTemplateSpec(InstanceBundle ib, ImportOptions opts,
                                                            Set<String> knownCustomSourceIds) {
        TemplateLogic.TemplateSpec spec = new TemplateLogic.TemplateSpec();
        spec.official = false;
        spec.builtin = false;
        spec.allowVerifiedOronixGlue = true;
        if (ib == null) return spec;

        boolean allowCustomApps = opts != null && opts.allowCustomApps;
        boolean allowEnvAndArgs = opts != null && opts.allowExtraEnvAndArgs;
        boolean allowCustomSources = opts != null && opts.allowNetworkAndSources
            && knownCustomSourceIds != null && !knownCustomSourceIds.isEmpty();

        spec.id = "config-import";
        spec.name = ib.effectiveDisplayName();
        spec.description = ib.description != null ? ib.description : "";
        spec.suggestedName = ib.name != null ? ib.name : "";
        spec.baseProfile = TemplateLogic.parseOptionalBaseProfile(ib.baseProfile);
        spec.fakeRoot = ib.fakeRoot;
        spec.username = GuestConfigLogic.sanitizeUsername(ib.username);
        spec.shell = sanitizeShell(ib.shell);
        spec.lang = GuestConfigLogic.sanitizeLang(ib.lang);
        spec.zink = ib.zink;
        spec.compatGlycin = ib.compatGlycin;
        spec.compatSandbox = ib.compatSandbox;
        spec.scale120 = ViewportLayoutLogic.clampScale120(ib.scale120);
        spec.extraEnv = allowEnvAndArgs ? GuestConfigLogic.filterSafeExtraEnv(ib.extraEnv) : "";

        Set<String> seenPkgs = new HashSet<>();
        for (PackageSpec p : ib.packages) {
            if (p == null || !p.isValid()) continue;
            boolean isBuiltin = p.isBuiltinSource();
            boolean allowCustom = !isBuiltin && allowCustomSources && knownCustomSourceIds.contains(p.sourceId);
            if (!isBuiltin && !allowCustom) continue;
            if (!seenPkgs.add(p.sourceId + "#" + p.attr)) continue;
            boolean trustedGlue = isBuiltin
                && NixStoreLogic.ORONIX_PACKAGES_SOURCE_ID.equals(p.sourceId)
                && NixStoreLogic.isTrustedOronixGlueAttr(p.attr);
            TemplateLogic.TemplatePkg tp = new TemplateLogic.TemplatePkg(
                p.sourceId, p.attr, p.allowUnfree, trustedGlue, null, allowCustom);
            if (tp.isValid()) spec.packages.add(tp);
        }

        for (Map.Entry<String, AppOverrideSpec> e : ib.appOverrides.entrySet()) {
            String key = sanitizeSingleLine(e.getKey(), 200);
            AppOverrideSpec src = e.getValue();
            if (key.isEmpty() || src == null) continue;
            TemplateLogic.TemplateAppOverride dst = new TemplateLogic.TemplateAppOverride();
            dst.extraArgs = allowEnvAndArgs ? sanitizeSingleLine(src.extraArgs, 1024) : "";
            dst.extraEnv = allowEnvAndArgs ? GuestConfigLogic.filterSafeExtraEnv(src.extraEnv) : "";
            dst.compatGlycin = src.compatGlycin;
            dst.compatSandbox = src.compatSandbox;
            dst.scale120 = ViewportLayoutLogic.clampScale120(src.scale120);
            dst.orientation = ViewportLayoutLogic.normalizeOrientation(src.orientation);
            dst.imeMode = ImePolicyLogic.normalizeImeModeOverride(src.imeMode);
            dst.disableAutoIme = src.disableAutoIme;
            dst.imeAutoPopup = ImePolicyLogic.normalizeAutoShowOverride(src.imeAutoPopup);
            dst.hwKbdMode = ImePolicyLogic.normalizeHwKbdModeOverride(src.hwKbdMode);
            dst.hwKbdAutoShow = ImePolicyLogic.normalizeAutoPopupOverride(src.hwKbdAutoShow);
            dst.floatingBtnMode = ImePolicyLogic.normalizeFloatingBtnModeOverride(src.floatingBtnMode);
            dst.imeDismissPolicy = ImePolicyLogic.normalizeDismissPolicyOverride(src.imeDismissPolicy);
            dst.backMode = ViewportLayoutLogic.normalizeBackModeOverride(src.backMode);
            dst.windowSize = ViewportLayoutLogic.normalizeWindowSize(src.windowSize);
            dst.recipe = DesktopEntryLogic.normalizeRecipeOverride(src.recipe);
            dst.hidden = src.hidden;
            if (!dst.isEmpty()) spec.appOverrides.put(key, dst);
        }

        if (allowCustomApps) {
            Set<String> seenApps = new HashSet<>();
            for (CustomAppSpec ca : ib.customApps) {
                if (ca == null || !ca.isValid() || !seenApps.add(ca.key)) continue;
                TemplateLogic.TemplateCustomApp tca = new TemplateLogic.TemplateCustomApp(
                    ca.key, ca.name, ca.exec, ca.terminal, ca.workDir);
                if (tca.isValid()) spec.customApps.add(tca);
            }
        }

        return spec;
    }

    /* ======================== SYNC URL VALIDATION ======================== */

    /**
     * Normalizes and validates a remote config/sync URL:
     * - Accepts {@code https://...} URLs, GitHub blob/raw URLs (auto-rewriting
     *   {@code github.com/<owner>/<repo>/blob/<ref>/<path>} to
     *   {@code https://raw.githubusercontent.com/<owner>/<repo>/<ref>/<path>}),
     *   and shorthand {@code github:<owner>/<repo>[@<ref>]/<path>}.
     * - Rejects cleartext {@code http://}, non-HTTPS schemes, embedded credentials ({@code user:pass@}),
     *   whitespace/control chars, path traversal, and loopback/unspecified hosts (SSRF protection
     *   aligned with {@link MirrorLogic#validateHttpRedirect}).
     * Returns the normalized {@code https://...} URL, or {@code ""} if rejected.
     */
    public static String normalizeSyncUrl(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        if (s.isEmpty() || s.length() > MAX_SYNC_URL_LEN) return "";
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
        } else {
            /* Reject cleartext http:// and any other scheme. */
            return "";
        }

        /* Reject any userinfo (including bare "@" in authority). */
        int authStart = 8; /* after "https://" */
        int authEnd = candidate.length();
        for (int i = authStart; i < candidate.length(); i++) {
            char c = candidate.charAt(i);
            if (c == '/' || c == '?' || c == '#') { authEnd = i; break; }
            if (c == '@') return "";
        }
        if (authEnd <= authStart) return "";

        URL u;
        try {
            u = new URL(candidate);
        } catch (MalformedURLException e) {
            return "";
        }
        if (!"https".equalsIgnoreCase(u.getProtocol())) return "";
        if (u.getUserInfo() != null && !u.getUserInfo().isEmpty()) return "";
        int port = u.getPort();
        if (port != -1 && (port < 1 || port > 65535)) return "";
        String host = u.getHost();
        if (host == null || host.trim().isEmpty()) return "";
        if (MirrorLogic.isLoopbackOrUnspecifiedHost(host)) return "";

        /* Auto-convert github.com/<owner>/<repo>/(blob|raw)/<ref>/<path> -> raw.githubusercontent.com */
        String hostLower = host.toLowerCase(Locale.ROOT);
        if (("github.com".equals(hostLower) || "www.github.com".equals(hostLower))
                && (port == -1 || port == 443)) {
            String rewritten = maybeRewriteGithubBlobUrl(u.getPath());
            if (rewritten != null) {
                if (rewritten.isEmpty()) return "";
                candidate = rewritten;
            }
        }

        /* Final defense-in-depth gate through MirrorLogic.validateHttpRedirect. */
        if (MirrorLogic.validateHttpRedirect("https://example.invalid/", "https://example.invalid/", candidate) != null) {
            return "";
        }
        return candidate;
    }

    private static String expandGithubShorthand(String spec) {
        if (spec == null || spec.isEmpty() || spec.startsWith("/")) return "";
        int q = spec.indexOf('?');
        if (q >= 0) return "";
        String[] segs = spec.split("/", -1);
        if (segs.length < 3) return "";
        String owner = segs[0];
        String repoPart = segs[1];
        String repo;
        String ref = "HEAD";
        int at = repoPart.indexOf('@');
        if (at >= 0) {
            repo = repoPart.substring(0, at);
            ref = repoPart.substring(at + 1);
        } else {
            repo = repoPart;
        }
        if (!isSafeGithubIdent(owner) || !isSafeGithubIdent(repo) || !isSafePathSegment(ref)) return "";
        StringBuilder path = new StringBuilder();
        for (int i = 2; i < segs.length; i++) {
            if (!isSafePathSegment(segs[i])) return "";
            if (path.length() > 0) path.append('/');
            path.append(segs[i]);
        }
        return "https://raw.githubusercontent.com/" + owner + "/" + repo + "/" + ref + "/" + path;
    }

    /** Returns rewritten URL if path is a GitHub blob/raw URL, "" if invalid traversal, or null if not a blob/raw URL. */
    private static String maybeRewriteGithubBlobUrl(String rawPath) {
        if (rawPath == null || !rawPath.startsWith("/")) return null;
        String trimmed = rawPath.substring(1);
        String[] segs = trimmed.split("/", -1);
        if (segs.length < 5) return null;
        if (!"blob".equals(segs[2]) && !"raw".equals(segs[2])) return null;
        String owner = segs[0];
        String repo = segs[1];
        if (!isSafeGithubIdent(owner) || !isSafeGithubIdent(repo)) return "";
        StringBuilder tail = new StringBuilder();
        for (int i = 3; i < segs.length; i++) {
            if (!isSafePathSegment(segs[i])) return "";
            if (tail.length() > 0) tail.append('/');
            tail.append(segs[i]);
        }
        return "https://raw.githubusercontent.com/" + owner + "/" + repo + "/" + tail;
    }

    private static boolean isSafeGithubIdent(String s) {
        if (s == null || s.isEmpty() || s.length() > 100 || ".".equals(s) || "..".equals(s)) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean ok = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z')
                || (c >= '0' && c <= '9') || c == '-' || c == '_' || c == '.';
            if (!ok) return false;
        }
        return true;
    }

    private static boolean isSafePathSegment(String s) {
        if (s == null || s.isEmpty() || ".".equals(s) || "..".equals(s)) return false;
        if (s.contains("..")) return false;
        return true;
    }

    /** Formats a short human-readable display label for a saved sync URL. */
    public static String shortUrlLabel(String normalizedUrl) {
        if (normalizedUrl == null || normalizedUrl.isEmpty()) return "";
        String s = normalizedUrl;
        if (s.startsWith("https://")) s = s.substring(8);
        if (s.startsWith("raw.githubusercontent.com/")) {
            s = "github:" + s.substring("raw.githubusercontent.com/".length());
        }
        return s.length() > 56 ? (s.substring(0, 53) + "...") : s;
    }

    /* ======================== SANITIZERS & ENV BLOCKING ======================== */

    static String filterAndRecordEnv(String raw, String contextLabel, List<String> blockedOut) {
        if (raw == null || raw.trim().isEmpty()) return "";
        if (blockedOut != null) {
            for (String line : raw.split("\\r?\\n")) {
                String s = line.trim();
                if (s.isEmpty() || s.startsWith("#")) continue;
                String key = "";
                if (s.startsWith("!")) {
                    key = s.substring(1).trim();
                } else if (s.startsWith("unset ") || s.startsWith("unset\t")) {
                    key = s.substring(5).trim();
                } else {
                    int eq = s.indexOf('=');
                    if (eq > 0) key = s.substring(0, eq).trim();
                }
                if (!key.isEmpty() && GuestConfigLogic.isDangerousEnvKey(key)) {
                    blockedOut.add(contextLabel + ": " + key);
                }
            }
        }
        return GuestConfigLogic.filterSafeExtraEnv(raw);
    }

    public static String sanitizeBindLines(String raw, String contextLabel, List<String> blockedOut) {
        if (raw == null || raw.trim().isEmpty()) return "";
        List<GuestConfigLogic.BindEntry> clean = new ArrayList<>();
        for (String line : raw.split("\\r?\\n")) {
            String s = line.trim();
            if (s.isEmpty() || s.startsWith("#")) continue;
            int c = s.indexOf(':');
            if (c <= 0 || c >= s.length() - 1) {
                if (blockedOut != null && contextLabel != null) {
                    blockedOut.add(contextLabel + ": invalid bind \"" + sanitizeSingleLine(s, 80) + "\"");
                }
                continue;
            }
            String host = s.substring(0, c).trim();
            String guest = s.substring(c + 1).trim();
            if (GuestConfigLogic.validateBindPairDetailed(host, guest) != null) {
                if (blockedOut != null && contextLabel != null) {
                    blockedOut.add(contextLabel + ": invalid bind \"" + sanitizeSingleLine(s, 80) + "\"");
                }
                continue;
            }
            if (!GuestConfigLogic.containsBind(clean, host, guest) && clean.size() < GuestConfigLogic.MAX_USER_BINDS) {
                clean.add(new GuestConfigLogic.BindEntry(host, guest));
            }
        }
        return GuestConfigLogic.formatBindEntries(clean);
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

    private static String sanitizeWorkDir(String raw) {
        if (raw == null) return "";
        String s = sanitizeSingleLine(raw, 256);
        if (s.isEmpty() || !s.startsWith("/")) return "";
        return s;
    }

    private static String sanitizeSingleLine(String raw, int maxLen) {
        if (raw == null) return "";
        StringBuilder sb = new StringBuilder();
        String s = raw.trim();
        for (int i = 0; i < s.length() && sb.length() < maxLen; i++) {
            char c = s.charAt(i);
            if (c >= 0x20 && c != 0x7f) sb.append(c);
        }
        return sb.toString().trim();
    }

    private static String sanitizeShortText(String raw, int maxLen) {
        if (raw == null) return "";
        StringBuilder sb = new StringBuilder();
        String s = raw.trim();
        for (int i = 0; i < s.length() && sb.length() < maxLen; i++) {
            char c = s.charAt(i);
            if (c == '\n' || (c >= 0x20 && c != 0x7f)) sb.append(c);
        }
        return sb.toString().trim();
    }

    private static String normalizeTheme(String raw) {
        if (THEME_LIGHT.equals(raw)) return THEME_LIGHT;
        if (THEME_DARK.equals(raw)) return THEME_DARK;
        return THEME_SYSTEM;
    }

    private static String normalizeTouchMode(String raw) {
        return TOUCH_TRACKPAD.equals(raw) ? TOUCH_TRACKPAD : TOUCH_DIRECT;
    }

    private static String normalizeGithubMirrorMode(String raw) {
        if (GithubMirrorPolicy.GH_MIRROR_MODE_DIRECT.equals(raw)) return GithubMirrorPolicy.GH_MIRROR_MODE_DIRECT;
        if (GithubMirrorPolicy.GH_MIRROR_MODE_CUSTOM.equals(raw)) return GithubMirrorPolicy.GH_MIRROR_MODE_CUSTOM;
        return GithubMirrorPolicy.GH_MIRROR_MODE_AUTO;
    }

    private static float clampTrackpadSensitivity(float v) {
        return Float.isFinite(v) ? Math.max(0.5f, Math.min(2.5f, v)) : 1.0f;
    }

    private static float clampUnit(float v, float fallback) {
        return Float.isFinite(v) ? Math.max(0f, Math.min(1f, v)) : fallback;
    }

    /* ======================== ZERO-DEP PRETTY JSON WRITER ======================== */

    private static final class JsonWriter {
        private final StringBuilder sb = new StringBuilder(1024);
        private final boolean[] needComma = new boolean[32];
        private int depth = 0;

        void beginObj() {
            sb.append('{');
            depth++;
            needComma[depth] = false;
        }

        void endObj() {
            boolean hadItems = needComma[depth];
            depth--;
            if (hadItems) {
                sb.append('\n');
                indent();
            }
            sb.append('}');
        }

        void beginArr() {
            sb.append('[');
            depth++;
            needComma[depth] = false;
        }

        void endArr() {
            boolean hadItems = needComma[depth];
            depth--;
            if (hadItems) {
                sb.append('\n');
                indent();
            }
            sb.append(']');
        }

        void key(String name) {
            if (needComma[depth]) sb.append(',');
            needComma[depth] = true;
            sb.append('\n');
            indent();
            sb.append(JsonStream.quoteJson(name)).append(": ");
        }

        void arrElem() {
            if (needComma[depth]) sb.append(',');
            needComma[depth] = true;
            sb.append('\n');
            indent();
        }

        void fieldStr(String k, String v) {
            key(k);
            sb.append(JsonStream.quoteJson(v));
        }

        void fieldBool(String k, boolean v) {
            key(k);
            sb.append(v ? "true" : "false");
        }

        void fieldInt(String k, int v) {
            key(k);
            sb.append(v);
        }

        void fieldLong(String k, long v) {
            key(k);
            sb.append(v);
        }

        void fieldFloat(String k, float v) {
            key(k);
            if (!Float.isFinite(v)) {
                sb.append('0');
            } else {
                String s = String.format(Locale.US, "%.4f", v);
                int end = s.length();
                while (end > 1 && s.charAt(end - 1) == '0' && s.charAt(end - 2) != '.') end--;
                sb.append(s, 0, end);
            }
        }

        void newline() {
            sb.append('\n');
        }

        private void indent() {
            for (int i = 0; i < depth; i++) sb.append("  ");
        }

        @Override
        public String toString() {
            return sb.toString();
        }
    }
}
