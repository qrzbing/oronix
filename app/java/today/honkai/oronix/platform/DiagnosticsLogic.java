package today.honkai.oronix.platform;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import today.honkai.oronix.core.JsonStream;

/**
 * Pure-JVM diagnostics redaction, report assembly, and TermServer WebSocket Origin validation
 * (zero android.* or org.json.* dependencies so it runs directly under {@code make test-java}).
 */
public final class DiagnosticsLogic {
    private DiagnosticsLogic() {}

    private static final String REDACTED = "<redacted>";
    public static final int MAX_UPLOAD_BYTES = 65536;
    public static final int MIN_UPLOAD_BYTES = 128;
    public static final String REPORT_HEADER_PREFIX = "=== Oronix Diagnostics";
    public static final String DIAG_USER_AGENT = "Oronix-Diag/1";
    public static final int PROBE_UNPROBED = -1;
    public static final int PROBE_MISSING = 0;
    public static final int PROBE_OK = 1;
    private static final Pattern DIAG_CODE_PATTERN = Pattern.compile("^OX-[0-9A-F]{4,8}$");

    private static final Set<String> BUILTIN_MIRROR_IDS = Collections.unmodifiableSet(
        new HashSet<>(Arrays.asList("nju", "cernet", "tuna", "bfsu", "ustc", "official", "manual")));

    private static final Pattern URL_USERINFO = Pattern.compile(
        "(?i)([a-z][a-z0-9+.-]{1,15}://)([^\\s/@\"'<>]+)@");

    private static final Pattern PROXY_ENV_ASSIGN = Pattern.compile(
        "(?i)(\\b(?:http|https|all)_proxy\\s*=\\s*)(?:\"[^\"\\r\\n]*\"|'[^'\\r\\n]*'|[^\\s;,\\r\\n\"')\\]}]+)");

    private static final Pattern AUTH_HEADER_LINE = Pattern.compile(
        "(?i)((?:^|[\\r\\n\\s(\\[;,])(?:proxy-authorization|authorization|set-cookie|cookie|x-auth-token|x-api-key|x-access-token)\\s*:\\s*)([^\\r\\n]+)");

    private static final Pattern BEARER_OR_BASIC = Pattern.compile(
        "(?i)\\b(Bearer|Basic)\\s+[A-Za-z0-9._~+/=-]{8,}");

    private static final Pattern SECRET_KV = Pattern.compile(
        "(?i)(\\b(?:access_token|refresh_token|auth_token|api_key|apikey|client_secret|private_key|token|password|passwd|secret)\\s*=\\s*)(?:\"[^\"\\r\\n]*\"|'[^'\\r\\n]*'|[^\\s&;,\\r\\n\"')\\]}]+)");

    private static final Pattern SECRET_COLON = Pattern.compile(
        "(?i)(\\b(?:access_token|refresh_token|auth_token|api_key|apikey|client_secret|private_key|password|passwd|secret|token)\\s*:\\s*)(?:\"[^\"\\r\\n]*\"|'[^'\\r\\n]*'|[^\\s&;,\\r\\n\"')\\]}]+)");

    private static final Pattern PULSE_COOKIE_EQ = Pattern.compile(
        "(?i)(\\bpulse[-_]cookie\\s*=\\s*)(?:\"[^\"\\r\\n]*\"|'[^'\\r\\n]*'|[^\\s&;,\\r\\n\"')\\]}]+)");

    private static final Pattern PULSE_COOKIE_VAL = Pattern.compile(
        "(?i)((?:^|[\\s(\\[])pulse[-_]cookie(?:\\s*:\\s*|\\s+))(?:\"[^\"\\r\\n]*\"|'[^'\\r\\n]*'|[0-9a-fA-F]{16,})");

    private static final Pattern NIX_ACCESS_TOKENS = Pattern.compile(
        "(?i)(\\b(?:extra-)?access-tokens\\s*=\\s*)([^\\r\\n]+)");

    private static final Pattern GITHUB_TOKEN_LITERAL = Pattern.compile(
        "\\b(?:gh[pousr]_[A-Za-z0-9_]{16,}|github_pat_[A-Za-z0-9_]{16,})\\b");

    private static final Pattern HOME_USER_PATH = Pattern.compile(
        "(/home/)([^/\\s\"'<>:,;)\\]]+)");

    private static final Pattern STORAGE_EMULATED_PATH = Pattern.compile(
        "(/storage/emulated/\\d+/)([^\\s\"'<>:,;)\\]]+)");

    private static final Pattern STORAGE_SD_UUID_PATH = Pattern.compile(
        "(/storage/[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}/)([^\\s\"'<>:,;)\\]]+)");

    private static final Pattern SDCARD_PATH = Pattern.compile(
        "((?:/mnt)?/sdcard/)([^\\s\"'<>:,;)\\]]+)");

    private static final Pattern DATA_MEDIA_PATH = Pattern.compile(
        "(/data/media/\\d+/)([^\\s\"'<>:,;)\\]]+)");

    private static final Pattern ANSI_OSC = Pattern.compile(
        "\u001b\\][^\u0007\u001b]*(?:\u0007|\u001b\\\\)");

    private static final Pattern ANSI_ESC2 = Pattern.compile("\u001b[@-_]");

    /* ======================== 1. TERMSERVER WEBSOCKET ORIGIN VALIDATION ======================== */

    /**
     * Validates an HTTP {@code Origin} header on {@code TermServer}'s {@code /ws} endpoint.
     * <ul>
     *   <li>Absent or blank Origin is allowed (native/non-browser loopback clients).</li>
     *   <li>Present Origin must be an exact same-origin match for {@code http://127.0.0.1:<port>}
     *       or {@code http://localhost:<port>} (case-insensitive scheme/host, exact decimal port,
     *       no path/query/fragment/userinfo/suffix spoofing; literal {@code "null"} is rejected).</li>
     * </ul>
     */
    public static boolean isAllowedTermWsOrigin(String origin, int boundPort) {
        if (boundPort <= 0 || boundPort > 65535) return false;
        if (origin == null) return true;
        for (int i = 0; i < origin.length(); i++) {
            char ch = origin.charAt(i);
            if (ch == '\r' || ch == '\n' || ch == '\0') return false;
        }
        String trimmed = origin.trim();
        if (trimmed.isEmpty()) return true;
        String lower = trimmed.toLowerCase(Locale.ROOT);
        return ("http://127.0.0.1:" + boundPort).equals(lower)
            || ("http://localhost:" + boundPort).equals(lower);
    }

    /* ======================== 2. DIAGNOSTICS DATA MODEL ======================== */

    public static final class RuntimeProbe {
        public final boolean hasManagedRtDir;
        public final boolean rtDirExists;
        public final boolean xwaylandExpected;
        public final boolean xwaylandDisplayExists;
        public final boolean portalExpected;
        public final boolean dbusSocketExists;
        public final boolean dmabufExpected;
        public final boolean dmabufMarkerExists;

        public RuntimeProbe(boolean hasManagedRtDir, boolean rtDirExists,
                            boolean xwaylandExpected, boolean xwaylandDisplayExists,
                            boolean portalExpected, boolean dbusSocketExists,
                            boolean dmabufExpected, boolean dmabufMarkerExists) {
            this.hasManagedRtDir = hasManagedRtDir;
            this.rtDirExists = rtDirExists;
            this.xwaylandExpected = xwaylandExpected;
            this.xwaylandDisplayExists = xwaylandDisplayExists;
            this.portalExpected = portalExpected;
            this.dbusSocketExists = dbusSocketExists;
            this.dmabufExpected = dmabufExpected;
            this.dmabufMarkerExists = dmabufMarkerExists;
        }
    }

    public static final class InstanceSummary {
        public final String distroLabel;
        public final String backend;
        public final boolean fakeRoot;
        public final boolean zinkEnabled;
        public final boolean running;
        public final String gpuState;
        public final String guestTurnip;
        public final int appCount;
        public final long cachedSizeBytes;
        public final int bindCount;
        public final boolean sharedSsh;
        public final boolean customProxy;
        public final String mirrorMode;
        public final String gpuVariantWarning;
        public final RuntimeProbe runtimeProbe;
        public final String guestGpuMode;
        public final String guestGpuPackId;
        public final boolean wsiCheckApplicable;
        public final List<String> missingWsiLibs;
        public final List<String> gpuQuirkEnvKeys;

        public InstanceSummary(String distroLabel, String backend, boolean fakeRoot, boolean zinkEnabled,
                               boolean running, String gpuState, String guestTurnip,
                               int appCount, long cachedSizeBytes, int bindCount,
                               boolean sharedSsh, boolean customProxy, String mirrorMode) {
            this(distroLabel, backend, fakeRoot, zinkEnabled, running, gpuState, guestTurnip,
                appCount, cachedSizeBytes, bindCount, sharedSsh, customProxy, mirrorMode, "", null);
        }

        public InstanceSummary(String distroLabel, String backend, boolean fakeRoot, boolean zinkEnabled,
                               boolean running, String gpuState, String guestTurnip,
                               int appCount, long cachedSizeBytes, int bindCount,
                               boolean sharedSsh, boolean customProxy, String mirrorMode,
                               String gpuVariantWarning) {
            this(distroLabel, backend, fakeRoot, zinkEnabled, running, gpuState, guestTurnip,
                appCount, cachedSizeBytes, bindCount, sharedSsh, customProxy, mirrorMode, gpuVariantWarning, null);
        }

        public InstanceSummary(String distroLabel, String backend, boolean fakeRoot, boolean zinkEnabled,
                               boolean running, String gpuState, String guestTurnip,
                               int appCount, long cachedSizeBytes, int bindCount,
                               boolean sharedSsh, boolean customProxy, String mirrorMode,
                               String gpuVariantWarning, RuntimeProbe runtimeProbe) {
            this(distroLabel, backend, fakeRoot, zinkEnabled, running, gpuState, guestTurnip,
                appCount, cachedSizeBytes, bindCount, sharedSsh, customProxy, mirrorMode,
                gpuVariantWarning, runtimeProbe, "", "", false, null, null);
        }

        public InstanceSummary(String distroLabel, String backend, boolean fakeRoot, boolean zinkEnabled,
                               boolean running, String gpuState, String guestTurnip,
                               int appCount, long cachedSizeBytes, int bindCount,
                               boolean sharedSsh, boolean customProxy, String mirrorMode,
                               String gpuVariantWarning, RuntimeProbe runtimeProbe,
                               String guestGpuMode, String guestGpuPackId,
                               boolean wsiCheckApplicable, List<String> missingWsiLibs,
                               List<String> gpuQuirkEnvKeys) {
            this.distroLabel = nn(distroLabel, "Nix");
            this.backend = nn(backend, "janux");
            this.fakeRoot = fakeRoot;
            this.zinkEnabled = zinkEnabled;
            this.running = running;
            this.gpuState = nn(gpuState, "unknown");
            this.guestTurnip = nn(guestTurnip, "none");
            this.appCount = appCount;
            this.cachedSizeBytes = cachedSizeBytes;
            this.bindCount = Math.max(0, bindCount);
            this.sharedSsh = sharedSsh;
            this.customProxy = customProxy;
            this.mirrorMode = nn(mirrorMode, "global");
            this.gpuVariantWarning = nn(gpuVariantWarning, "");
            this.runtimeProbe = runtimeProbe;
            this.guestGpuMode = nn(guestGpuMode, "");
            this.guestGpuPackId = nn(guestGpuPackId, "");
            this.wsiCheckApplicable = wsiCheckApplicable;
            this.missingWsiLibs = sanitizeTokenList(missingWsiLibs);
            this.gpuQuirkEnvKeys = sanitizeTokenList(gpuQuirkEnvKeys);
        }
    }

    public static final class ExitSummary {
        public final String timestampUtc;
        public final int reason;
        public final int status;
        public final String description;
        public final String processTag;

        public ExitSummary(String timestampUtc, int reason, int status, String description) {
            this(timestampUtc, reason, status, description, "");
        }

        public ExitSummary(String timestampUtc, int reason, int status, String description, String processTag) {
            this.timestampUtc = nn(timestampUtc, "");
            this.reason = reason;
            this.status = status;
            this.description = nn(description, "");
            this.processTag = nn(processTag, "");
        }
    }

    public static final class Snapshot {
        public final String generatedAtUtc;
        public final String appVersion;
        public final int appVersionCode;
        public final String appLang;

        public final String manufacturer;
        public final String brand;
        public final String model;
        public final String socModel;
        public final String abi;
        public final String supported64BitAbis;
        public final String packagedJanuxAbi;
        public final String abiWarning;
        public final int sdkInt;
        public final String androidRelease;
        public final String kernelRelease;
        public final String kernelMachine;

        public final long availMemBytes;
        public final long totalMemBytes;
        public final String computeHealthLevel;
        public final int thermalStatus;

        public final String gpuRenderer;
        public final String recommendedTurnipVariant;
        public final String gpuCatalogV2Status;
        public final String hostDriverV2Meta;
        public final String guestGpuStoreStatus;
        public final List<String> activeGpuQuirkEnvKeys;
        public final String globalGpuStateLabel;
        public final String waylandGpuStatusDetail;
        public final String hostTurnipVersion;
        public final String gpuVariantWarning;
        public final String hostTurnipBreakerError;
        public final String hostGpuMode;
        public final String hostSysVkBreakerError;
        public final String systemVulkanProbe;
        public final List<String> deviceNodeProbes;
        public final boolean globalZinkEnabled;
        public final boolean customVkIcdSet;
        public final boolean experimentalVgbmEnabled;
        public final boolean hostDmaheapImport;
        public final boolean hostNeedsGuestPresentSync;

        public final boolean compatGlycinDisabled;
        public final boolean compatSandboxDisabled;
        public final boolean allowDataControl;

        public final int phantomMonitorSetting;
        public final int liveChildProcs;
        public final int peakChildProcs;
        public final boolean batteryOptIgnored;
        public final boolean keepCpuAwake;
        public final boolean wakeLockHeld;
        public final boolean allFilesAccessGranted;
        public final String latestIncidentSummary;
        public final List<ExitSummary> recentAppExits;

        public final String mirrorPresetId;
        public final boolean syncMirrorsEnabled;
        public final boolean customProxyEnabled;
        public final String githubMirrorMode;
        public final boolean githubTokenConfigured;
        public final boolean extraCachesEnabled;

        public final boolean waylandRunning;
        public final int waylandSocketState;
        public final boolean pulseRunning;
        public final boolean micPrefEnabled;
        public final boolean recordAudioGranted;
        public final String micPreset;
        public final boolean micFgsDeferred;
        public final boolean activeRecordStreams;
        public final boolean gamepadRunning;
        public final int connectedGamepadCount;
        public final String usbBridgeSummary;
        public final boolean usbSdlHidLibusb;
        public final String usbStorageSummary;
        public final int activePortalCount;
        public final int runningInstanceCount;
        public final int openWindowCount;
        public final int runningAppCount;
        public final int runningTerminalCount;
        public final int runningDedicatedTerminalCount;
        public final long sharedNixSizeBytes;
        public final String bootstrapCacheLabel;
        public final List<InstanceSummary> instances;

        public final List<String> eventLogs;
        public final List<String> appLogs;
        public final List<String> nativeLogcat;
        public final List<String> waylandNativeLogs;

        private Snapshot(Builder b) {
            this.generatedAtUtc = nn(b.generatedAtUtc, "");
            this.appVersion = nn(b.appVersion, "unknown");
            this.appVersionCode = b.appVersionCode;
            this.appLang = nn(b.appLang, "system");
            this.manufacturer = nn(b.manufacturer, "");
            this.brand = nn(b.brand, "");
            this.model = nn(b.model, "");
            this.socModel = nn(b.socModel, "");
            this.abi = nn(b.abi, "unknown");
            this.supported64BitAbis = nn(b.supported64BitAbis, "");
            this.packagedJanuxAbi = nn(b.packagedJanuxAbi, "");
            this.abiWarning = nn(b.abiWarning, "");
            this.sdkInt = b.sdkInt;
            this.androidRelease = nn(b.androidRelease, "");
            this.kernelRelease = nn(b.kernelRelease, "");
            this.kernelMachine = nn(b.kernelMachine, "");
            this.availMemBytes = b.availMemBytes;
            this.totalMemBytes = b.totalMemBytes;
            this.computeHealthLevel = nn(b.computeHealthLevel, "unknown");
            this.thermalStatus = b.thermalStatus;
            this.gpuRenderer = nn(b.gpuRenderer, "");
            this.recommendedTurnipVariant = nn(b.recommendedTurnipVariant, "");
            this.gpuCatalogV2Status = nn(b.gpuCatalogV2Status, "");
            this.hostDriverV2Meta = nn(b.hostDriverV2Meta, "");
            this.guestGpuStoreStatus = nn(b.guestGpuStoreStatus, "");
            this.activeGpuQuirkEnvKeys = sanitizeTokenList(b.activeGpuQuirkEnvKeys);
            this.globalGpuStateLabel = nn(b.globalGpuStateLabel, "unknown");
            this.waylandGpuStatusDetail = nn(b.waylandGpuStatusDetail, "unknown");
            this.hostTurnipVersion = nn(b.hostTurnipVersion, "");
            this.gpuVariantWarning = nn(b.gpuVariantWarning, "");
            this.hostTurnipBreakerError = nn(b.hostTurnipBreakerError, "");
            this.hostGpuMode = nn(b.hostGpuMode, "");
            this.hostSysVkBreakerError = nn(b.hostSysVkBreakerError, "");
            this.systemVulkanProbe = nn(b.systemVulkanProbe, "");
            this.deviceNodeProbes = immList(b.deviceNodeProbes);
            this.globalZinkEnabled = b.globalZinkEnabled;
            this.customVkIcdSet = b.customVkIcdSet;
            this.experimentalVgbmEnabled = b.experimentalVgbmEnabled;
            this.hostDmaheapImport = b.hostDmaheapImport;
            this.hostNeedsGuestPresentSync = b.hostNeedsGuestPresentSync;
            this.compatGlycinDisabled = b.compatGlycinDisabled;
            this.compatSandboxDisabled = b.compatSandboxDisabled;
            this.allowDataControl = b.allowDataControl;
            this.phantomMonitorSetting = b.phantomMonitorSetting;
            this.liveChildProcs = b.liveChildProcs;
            this.peakChildProcs = b.peakChildProcs;
            this.batteryOptIgnored = b.batteryOptIgnored;
            this.keepCpuAwake = b.keepCpuAwake;
            this.wakeLockHeld = b.wakeLockHeld;
            this.allFilesAccessGranted = b.allFilesAccessGranted;
            this.latestIncidentSummary = nn(b.latestIncidentSummary, "");
            this.recentAppExits = immList(b.recentAppExits);
            this.mirrorPresetId = sanitizeMirrorId(b.mirrorPresetId);
            this.syncMirrorsEnabled = b.syncMirrorsEnabled;
            this.customProxyEnabled = b.customProxyEnabled;
            this.githubMirrorMode = sanitizeGithubMode(b.githubMirrorMode);
            this.githubTokenConfigured = b.githubTokenConfigured;
            this.extraCachesEnabled = b.extraCachesEnabled;
            this.waylandRunning = b.waylandRunning;
            this.waylandSocketState = b.waylandSocketState;
            this.pulseRunning = b.pulseRunning;
            this.micPrefEnabled = b.micPrefEnabled;
            this.recordAudioGranted = b.recordAudioGranted;
            this.micPreset = AudioFocusLogic.normalizeMicPreset(b.micPreset);
            this.micFgsDeferred = b.micFgsDeferred;
            this.activeRecordStreams = b.activeRecordStreams;
            this.gamepadRunning = b.gamepadRunning;
            this.connectedGamepadCount = Math.max(0, b.connectedGamepadCount);
            this.usbBridgeSummary = nn(b.usbBridgeSummary, "");
            this.usbSdlHidLibusb = b.usbSdlHidLibusb;
            this.usbStorageSummary = nn(b.usbStorageSummary, "");
            this.activePortalCount = Math.max(0, b.activePortalCount);
            this.runningInstanceCount = Math.max(0, b.runningInstanceCount);
            this.openWindowCount = Math.max(0, b.openWindowCount);
            this.runningAppCount = Math.max(0, b.runningAppCount);
            this.runningTerminalCount = Math.max(0, b.runningTerminalCount);
            this.runningDedicatedTerminalCount = Math.max(0, b.runningDedicatedTerminalCount);
            this.sharedNixSizeBytes = b.sharedNixSizeBytes;
            this.bootstrapCacheLabel = nn(b.bootstrapCacheLabel, "");
            this.instances = immList(b.instances);
            this.eventLogs = immList(b.eventLogs);
            this.appLogs = immList(b.appLogs);
            this.nativeLogcat = immList(b.nativeLogcat);
            this.waylandNativeLogs = immList(b.waylandNativeLogs);
        }

        public static Builder builder() {
            return new Builder();
        }

        public static final class Builder {
            private String generatedAtUtc = "";
            private String appVersion = "";
            private int appVersionCode;
            private String appLang = "";
            private String manufacturer = "";
            private String brand = "";
            private String model = "";
            private String socModel = "";
            private String abi = "";
            private String supported64BitAbis = "";
            private String packagedJanuxAbi = "";
            private String abiWarning = "";
            private int sdkInt;
            private String androidRelease = "";
            private String kernelRelease = "";
            private String kernelMachine = "";
            private long availMemBytes = -1L;
            private long totalMemBytes = -1L;
            private String computeHealthLevel = "";
            private int thermalStatus = ReliabilityLogic.THERMAL_UNKNOWN;
            private String gpuRenderer = "";
            private String recommendedTurnipVariant = "";
            private String gpuCatalogV2Status = "";
            private String hostDriverV2Meta = "";
            private String guestGpuStoreStatus = "";
            private List<String> activeGpuQuirkEnvKeys;
            private String globalGpuStateLabel = "";
            private String waylandGpuStatusDetail = "";
            private String hostTurnipVersion = "";
            private String gpuVariantWarning = "";
            private String hostTurnipBreakerError = "";
            private String hostGpuMode = "";
            private String hostSysVkBreakerError = "";
            private String systemVulkanProbe = "";
            private List<String> deviceNodeProbes;
            private boolean globalZinkEnabled;
            private boolean customVkIcdSet;
            private boolean experimentalVgbmEnabled;
            private boolean hostDmaheapImport;
            private boolean hostNeedsGuestPresentSync;
            private boolean compatGlycinDisabled;
            private boolean compatSandboxDisabled;
            private boolean allowDataControl;
            private int phantomMonitorSetting = ReliabilityLogic.PHANTOM_SETTING_UNKNOWN;
            private int liveChildProcs = -1;
            private int peakChildProcs = -1;
            private boolean batteryOptIgnored;
            private boolean keepCpuAwake;
            private boolean wakeLockHeld;
            private boolean allFilesAccessGranted;
            private String latestIncidentSummary = "";
            private List<ExitSummary> recentAppExits;
            private String mirrorPresetId = "";
            private boolean syncMirrorsEnabled;
            private boolean customProxyEnabled;
            private String githubMirrorMode = "";
            private boolean githubTokenConfigured;
            private boolean extraCachesEnabled;
            private boolean waylandRunning;
            private int waylandSocketState = PROBE_UNPROBED;
            private boolean pulseRunning;
            private boolean micPrefEnabled;
            private boolean recordAudioGranted;
            private String micPreset = AudioFocusLogic.MIC_PRESET_VOICE_COMM;
            private boolean micFgsDeferred;
            private boolean activeRecordStreams;
            private boolean gamepadRunning;
            private int connectedGamepadCount;
            private String usbBridgeSummary = "";
            private boolean usbSdlHidLibusb;
            private String usbStorageSummary = "";
            private int activePortalCount;
            private int runningInstanceCount;
            private int openWindowCount;
            private int runningAppCount;
            private int runningTerminalCount;
            private int runningDedicatedTerminalCount;
            private long sharedNixSizeBytes = -1L;
            private String bootstrapCacheLabel = "";
            private List<InstanceSummary> instances;
            private List<String> eventLogs;
            private List<String> appLogs;
            private List<String> nativeLogcat;
            private List<String> waylandNativeLogs;

            public Builder generatedAtUtc(String v) { this.generatedAtUtc = v; return this; }
            public Builder appVersion(String v) { this.appVersion = v; return this; }
            public Builder appVersionCode(int v) { this.appVersionCode = v; return this; }
            public Builder appLang(String v) { this.appLang = v; return this; }
            public Builder manufacturer(String v) { this.manufacturer = v; return this; }
            public Builder brand(String v) { this.brand = v; return this; }
            public Builder model(String v) { this.model = v; return this; }
            public Builder socModel(String v) { this.socModel = v; return this; }
            public Builder abi(String v) { this.abi = v; return this; }
            public Builder supported64BitAbis(String v) { this.supported64BitAbis = v; return this; }
            public Builder packagedJanuxAbi(String v) { this.packagedJanuxAbi = v; return this; }
            public Builder abiWarning(String v) { this.abiWarning = v; return this; }
            public Builder sdkInt(int v) { this.sdkInt = v; return this; }
            public Builder androidRelease(String v) { this.androidRelease = v; return this; }
            public Builder kernelRelease(String v) { this.kernelRelease = v; return this; }
            public Builder kernelMachine(String v) { this.kernelMachine = v; return this; }
            public Builder availMemBytes(long v) { this.availMemBytes = v; return this; }
            public Builder totalMemBytes(long v) { this.totalMemBytes = v; return this; }
            public Builder computeHealthLevel(String v) { this.computeHealthLevel = v; return this; }
            public Builder thermalStatus(int v) { this.thermalStatus = v; return this; }
            public Builder gpuRenderer(String v) { this.gpuRenderer = v; return this; }
            public Builder recommendedTurnipVariant(String v) { this.recommendedTurnipVariant = v; return this; }
            public Builder gpuCatalogV2Status(String v) { this.gpuCatalogV2Status = v; return this; }
            public Builder hostDriverV2Meta(String v) { this.hostDriverV2Meta = v; return this; }
            public Builder guestGpuStoreStatus(String v) { this.guestGpuStoreStatus = v; return this; }
            public Builder activeGpuQuirkEnvKeys(List<String> v) { this.activeGpuQuirkEnvKeys = v; return this; }
            public Builder globalGpuStateLabel(String v) { this.globalGpuStateLabel = v; return this; }
            public Builder waylandGpuStatusDetail(String v) { this.waylandGpuStatusDetail = v; return this; }
            public Builder hostTurnipVersion(String v) { this.hostTurnipVersion = v; return this; }
            public Builder gpuVariantWarning(String v) { this.gpuVariantWarning = v; return this; }
            public Builder hostTurnipBreakerError(String v) { this.hostTurnipBreakerError = v; return this; }
            public Builder hostGpuMode(String v) { this.hostGpuMode = v; return this; }
            public Builder hostSysVkBreakerError(String v) { this.hostSysVkBreakerError = v; return this; }
            public Builder systemVulkanProbe(String v) { this.systemVulkanProbe = v; return this; }
            public Builder deviceNodeProbes(List<String> v) { this.deviceNodeProbes = v; return this; }
            public Builder globalZinkEnabled(boolean v) { this.globalZinkEnabled = v; return this; }
            public Builder customVkIcdSet(boolean v) { this.customVkIcdSet = v; return this; }
            public Builder experimentalVgbmEnabled(boolean v) { this.experimentalVgbmEnabled = v; return this; }
            public Builder hostDmaheapImport(boolean v) { this.hostDmaheapImport = v; return this; }
            public Builder hostNeedsGuestPresentSync(boolean v) { this.hostNeedsGuestPresentSync = v; return this; }
            public Builder compatGlycinDisabled(boolean v) { this.compatGlycinDisabled = v; return this; }
            public Builder compatSandboxDisabled(boolean v) { this.compatSandboxDisabled = v; return this; }
            public Builder allowDataControl(boolean v) { this.allowDataControl = v; return this; }
            public Builder phantomMonitorSetting(int v) { this.phantomMonitorSetting = v; return this; }
            public Builder liveChildProcs(int v) { this.liveChildProcs = v; return this; }
            public Builder peakChildProcs(int v) { this.peakChildProcs = v; return this; }
            public Builder batteryOptIgnored(boolean v) { this.batteryOptIgnored = v; return this; }
            public Builder keepCpuAwake(boolean v) { this.keepCpuAwake = v; return this; }
            public Builder wakeLockHeld(boolean v) { this.wakeLockHeld = v; return this; }
            public Builder allFilesAccessGranted(boolean v) { this.allFilesAccessGranted = v; return this; }
            public Builder latestIncidentSummary(String v) { this.latestIncidentSummary = v; return this; }
            public Builder recentAppExits(List<ExitSummary> v) { this.recentAppExits = v; return this; }
            public Builder mirrorPresetId(String v) { this.mirrorPresetId = v; return this; }
            public Builder syncMirrorsEnabled(boolean v) { this.syncMirrorsEnabled = v; return this; }
            public Builder customProxyEnabled(boolean v) { this.customProxyEnabled = v; return this; }
            public Builder githubMirrorMode(String v) { this.githubMirrorMode = v; return this; }
            public Builder githubTokenConfigured(boolean v) { this.githubTokenConfigured = v; return this; }
            public Builder extraCachesEnabled(boolean v) { this.extraCachesEnabled = v; return this; }
            public Builder waylandRunning(boolean v) { this.waylandRunning = v; return this; }
            public Builder waylandSocketState(int v) { this.waylandSocketState = v; return this; }
            public Builder pulseRunning(boolean v) { this.pulseRunning = v; return this; }
            public Builder micPrefEnabled(boolean v) { this.micPrefEnabled = v; return this; }
            public Builder recordAudioGranted(boolean v) { this.recordAudioGranted = v; return this; }
            public Builder micPreset(String v) { this.micPreset = v; return this; }
            public Builder micFgsDeferred(boolean v) { this.micFgsDeferred = v; return this; }
            public Builder activeRecordStreams(boolean v) { this.activeRecordStreams = v; return this; }
            public Builder gamepadRunning(boolean v) { this.gamepadRunning = v; return this; }
            public Builder connectedGamepadCount(int v) { this.connectedGamepadCount = v; return this; }
            public Builder usbBridgeSummary(String v) { this.usbBridgeSummary = v; return this; }
            public Builder usbSdlHidLibusb(boolean v) { this.usbSdlHidLibusb = v; return this; }
            public Builder usbStorageSummary(String v) { this.usbStorageSummary = v; return this; }
            public Builder activePortalCount(int v) { this.activePortalCount = v; return this; }
            public Builder runningInstanceCount(int v) { this.runningInstanceCount = v; return this; }
            public Builder openWindowCount(int v) { this.openWindowCount = v; return this; }
            public Builder runningAppCount(int v) { this.runningAppCount = v; return this; }
            public Builder runningTerminalCount(int v) { this.runningTerminalCount = v; return this; }
            public Builder runningDedicatedTerminalCount(int v) { this.runningDedicatedTerminalCount = v; return this; }
            public Builder sharedNixSizeBytes(long v) { this.sharedNixSizeBytes = v; return this; }
            public Builder bootstrapCacheLabel(String v) { this.bootstrapCacheLabel = v; return this; }
            public Builder instances(List<InstanceSummary> v) { this.instances = v; return this; }
            public Builder eventLogs(List<String> v) { this.eventLogs = v; return this; }
            public Builder appLogs(List<String> v) { this.appLogs = v; return this; }
            public Builder nativeLogcat(List<String> v) { this.nativeLogcat = v; return this; }
            public Builder waylandNativeLogs(List<String> v) { this.waylandNativeLogs = v; return this; }

            public Snapshot build() {
                return new Snapshot(this);
            }
        }
    }

    /* ======================== 3. REDACTION & SANITIZATION ======================== */

    /**
     * Redacts credentials, tokens, cookies, proxy URLs, and personal paths while keeping
     * technical diagnostics (/nix/store/..., /etc/..., /proc/..., today.honkai.oronix,
     * SoC, Android API, kernel, GPU/Turnip versions, errno, stack traces) intact.
     */
    public static String redact(String text) {
        if (text == null || text.isEmpty()) return "";
        String out = ReliabilityLogic.stripAnsi(text);
        out = URL_USERINFO.matcher(out).replaceAll("$1" + REDACTED + "@");
        out = PROXY_ENV_ASSIGN.matcher(out).replaceAll("$1" + REDACTED);
        out = AUTH_HEADER_LINE.matcher(out).replaceAll("$1" + REDACTED);
        out = BEARER_OR_BASIC.matcher(out).replaceAll("$1 " + REDACTED);
        out = SECRET_KV.matcher(out).replaceAll("$1" + REDACTED);
        out = SECRET_COLON.matcher(out).replaceAll("$1" + REDACTED);
        out = PULSE_COOKIE_EQ.matcher(out).replaceAll("$1" + REDACTED);
        out = PULSE_COOKIE_VAL.matcher(out).replaceAll("$1" + REDACTED);
        out = NIX_ACCESS_TOKENS.matcher(out).replaceAll("$1" + REDACTED);
        out = GITHUB_TOKEN_LITERAL.matcher(out).replaceAll(REDACTED);
        out = HOME_USER_PATH.matcher(out).replaceAll("$1" + REDACTED);
        out = STORAGE_EMULATED_PATH.matcher(out).replaceAll("$1" + REDACTED);
        out = STORAGE_SD_UUID_PATH.matcher(out).replaceAll("$1" + REDACTED);
        out = SDCARD_PATH.matcher(out).replaceAll("$1" + REDACTED);
        out = DATA_MEDIA_PATH.matcher(out).replaceAll("$1" + REDACTED);
        return out;
    }

    /**
     * Strips ANSI/OSC/control sequences from a raw PTY tail and returns up to {@code maxLines}
     * non-empty tail lines, each capped to {@code maxLineChars}.
     */
    public static List<String> extractBoundedTailLines(String rawTail, int maxLines, int maxLineChars) {
        if (rawTail == null || rawTail.isEmpty() || maxLines <= 0 || maxLineChars <= 0) {
            return Collections.emptyList();
        }
        String clean = ANSI_OSC.matcher(rawTail).replaceAll("");
        clean = ReliabilityLogic.stripAnsi(clean);
        clean = ANSI_ESC2.matcher(clean).replaceAll("");
        clean = clean.replace("\r\n", "\n");
        String[] rawLines = clean.split("\n", -1);
        List<String> filtered = new ArrayList<>();
        for (String rawLine : rawLines) {
            if (rawLine == null || rawLine.isEmpty()) continue;
            String chosen;
            if (rawLine.indexOf('\r') >= 0) {
                String[] segs = rawLine.split("\r", -1);
                chosen = "";
                for (int i = segs.length - 1; i >= 0; i--) {
                    String cand = stripLineControlChars(segs[i]).trim();
                    if (!cand.isEmpty()) {
                        chosen = cand;
                        break;
                    }
                }
            } else {
                chosen = stripLineControlChars(rawLine).trim();
            }
            int start = 0;
            while (start < chosen.length() && chosen.charAt(start) == '\uFFFD') start++;
            if (start > 0) chosen = chosen.substring(start).trim();
            if (chosen.isEmpty()) continue;
            if (chosen.length() > maxLineChars) {
                chosen = maxLineChars > 3
                    ? (chosen.substring(0, maxLineChars - 3) + "...")
                    : chosen.substring(0, maxLineChars);
            }
            filtered.add(chosen);
        }
        if (filtered.isEmpty()) return Collections.emptyList();
        if (filtered.size() > maxLines) {
            return Collections.unmodifiableList(
                new ArrayList<>(filtered.subList(filtered.size() - maxLines, filtered.size())));
        }
        return Collections.unmodifiableList(filtered);
    }

    private static String stripLineControlChars(String s) {
        if (s == null || s.isEmpty()) return "";
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\t') {
                sb.append(' ');
            } else if (c >= 0x20 && c != 0x7f) {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    public static String sanitizeMirrorId(String raw) {
        if (raw == null) return "default";
        String s = raw.trim().toLowerCase(Locale.ROOT);
        if (s.isEmpty()) return "default";
        return BUILTIN_MIRROR_IDS.contains(s) ? s : "custom";
    }

    public static String sanitizeGithubMode(String raw) {
        if (raw == null) return "auto";
        String s = raw.trim().toLowerCase(Locale.ROOT);
        if ("direct".equals(s) || "custom".equals(s) || "auto".equals(s)) return s;
        return "auto";
    }

    public static String exportFileName(String timestampStamp) {
        StringBuilder clean = new StringBuilder(24);
        if (timestampStamp != null) {
            for (int i = 0; i < timestampStamp.length() && clean.length() < 24; i++) {
                char c = timestampStamp.charAt(i);
                if ((c >= '0' && c <= '9') || c == '-' || c == '_') clean.append(c);
            }
        }
        String suffix = clean.length() > 0 ? clean.toString() : "report";
        return "oronix-diagnostics-" + suffix + ".txt";
    }

    public static String exitReasonLabel(int reason) {
        switch (reason) {
            case ReliabilityLogic.EXIT_REASON_UNKNOWN: return "UNKNOWN";
            case ReliabilityLogic.EXIT_REASON_EXIT_SELF: return "EXIT_SELF";
            case ReliabilityLogic.EXIT_REASON_SIGNALED: return "SIGNALED";
            case ReliabilityLogic.EXIT_REASON_LOW_MEMORY: return "LOW_MEMORY";
            case ReliabilityLogic.EXIT_REASON_CRASH: return "CRASH";
            case ReliabilityLogic.EXIT_REASON_CRASH_NATIVE: return "CRASH_NATIVE";
            case ReliabilityLogic.EXIT_REASON_ANR: return "ANR";
            case ReliabilityLogic.EXIT_REASON_EXCESSIVE_RESOURCE_USAGE: return "EXCESSIVE_RESOURCE_USAGE";
            case ReliabilityLogic.EXIT_REASON_USER_REQUESTED: return "USER_REQUESTED";
            case ReliabilityLogic.EXIT_REASON_USER_STOPPED: return "USER_STOPPED";
            case ReliabilityLogic.EXIT_REASON_OTHER: return "OTHER";
            case ReliabilityLogic.EXIT_REASON_FREEZER: return "FREEZER";
            default: return "REASON_" + reason;
        }
    }

    public static String thermalLabel(int thermalStatus) {
        switch (thermalStatus) {
            case ReliabilityLogic.THERMAL_NONE: return "none";
            case ReliabilityLogic.THERMAL_LIGHT: return "light";
            case ReliabilityLogic.THERMAL_MODERATE: return "moderate";
            case ReliabilityLogic.THERMAL_SEVERE: return "severe";
            case ReliabilityLogic.THERMAL_CRITICAL: return "critical";
            case ReliabilityLogic.THERMAL_EMERGENCY: return "emergency";
            case ReliabilityLogic.THERMAL_SHUTDOWN: return "shutdown";
            default: return "unknown";
        }
    }

    public static String phantomStatusLabel(int sdkInt, int setting) {
        if (sdkInt < 31) return "n/a (API < 31)";
        if (setting == ReliabilityLogic.PHANTOM_SETTING_DISABLED) return "disabled";
        if (setting == ReliabilityLogic.PHANTOM_SETTING_ENABLED_OR_DEFAULT) return "enabled/default (32-proc cap)";
        return "unknown (API " + sdkInt + ")";
    }

    public static String formatWaylandServiceState(boolean running, int socketState) {
        if (!running) return "stopped";
        if (socketState == PROBE_OK) return "running (socket ok)";
        if (socketState == PROBE_MISSING) return "running (SOCKET MISSING!)";
        return "running";
    }

    public static String formatInstanceRuntimeProbe(RuntimeProbe p) {
        if (p == null) return "";
        if (!p.hasManagedRtDir) return "custom-rt";
        if (!p.rtDirExists) return "MISSING(rtDir)";
        List<String> missing = new ArrayList<>(3);
        if (p.xwaylandExpected && !p.xwaylandDisplayExists) missing.add("xwayland-display");
        if (p.portalExpected && !p.dbusSocketExists) missing.add("bus");
        if (p.dmabufExpected && !p.dmabufMarkerExists) missing.add("wl-dmabuf");
        if (!missing.isEmpty()) {
            return "MISSING(" + String.join(",", missing) + ")";
        }
        List<String> present = new ArrayList<>(3);
        if (p.xwaylandDisplayExists) present.add("xwl");
        if (p.dbusSocketExists) present.add("bus");
        if (p.dmabufMarkerExists) present.add("dmabuf");
        return present.isEmpty() ? "ok" : ("ok(" + String.join(",", present) + ")");
    }

    public static String formatBytes(long bytes) {
        if (bytes < 0L) return "unknown";
        if (bytes < 1024L) return bytes + " B";
        if (bytes < 1024L * 1024L) return String.format(Locale.US, "%.0f KiB", bytes / 1024.0);
        if (bytes < 1024L * 1024L * 1024L) return String.format(Locale.US, "%.1f MiB", bytes / (1024.0 * 1024.0));
        return String.format(Locale.US, "%.2f GiB", bytes / (1024.0 * 1024.0 * 1024.0));
    }

    /** Formats signed Catalog v2 verification &amp; cache status for diagnostics reports. */
    public static String formatCatalogV2Status(boolean verified, long catalogSeq, String generatedAt) {
        if (!verified) {
            return "seed-only fallback (no verified online catalog cached)";
        }
        StringBuilder sb = new StringBuilder("verified (seq=").append(Math.max(0L, catalogSeq));
        String gen = nn(generatedAt, "");
        if (!gen.isEmpty()) {
            sb.append(", generated=").append(gen);
        }
        sb.append(", source=Era-Nova/oronix-gpu)");
        return sb.toString();
    }

    /** Formats safe redacted Host Vulkan driver v2 metadata (prefix-only SHA-256). */
    public static String formatHostDriverV2Meta(String family,
                                                String channel,
                                                String version,
                                                int minApi,
                                                boolean needsLibHardware,
                                                String sha256,
                                                String source) {
        String fam = nn(family, "");
        String ch = nn(channel, "");
        String ver = nn(version, "");
        String sha = shortShaPrefix(sha256);
        String src = nn(source, "");
        if (fam.isEmpty() && ch.isEmpty() && ver.isEmpty() && sha.isEmpty()) {
            return "not installed";
        }
        List<String> parts = new ArrayList<>(7);
        if (!fam.isEmpty()) parts.add("family=" + fam);
        parts.add("channel=" + (!ch.isEmpty() ? ch : "local"));
        if (!ver.isEmpty()) parts.add("ver=" + ver);
        if (minApi > 0) parts.add("minApi=" + minApi);
        parts.add("libhardware=" + (needsLibHardware ? "yes" : "no"));
        if (!sha.isEmpty()) parts.add("sha256=" + sha);
        if (!src.isEmpty()) parts.add("source=" + src);
        return String.join(" \u00b7 ", parts);
    }

    /** Formats safe redacted Guest {@code /run/oronix/gpu} pack store summary. */
    public static String formatGuestGpuStoreSummary(String currentPackId,
                                                    String family,
                                                    String channel,
                                                    String version,
                                                    String sha256,
                                                    int totalInstalledPacks) {
        int count = Math.max(0, totalInstalledPacks);
        String pid = nn(currentPackId, "");
        if (pid.isEmpty()) {
            return "current=none \u00b7 installedPacks=" + count;
        }
        List<String> parts = new ArrayList<>(6);
        parts.add("current=" + pid);
        String fam = nn(family, "");
        if (!fam.isEmpty()) parts.add("family=" + fam);
        String ch = nn(channel, "");
        parts.add("channel=" + (!ch.isEmpty() ? ch : "local"));
        String ver = nn(version, "");
        if (!ver.isEmpty()) parts.add("ver=" + ver);
        String sha = shortShaPrefix(sha256);
        if (!sha.isEmpty()) parts.add("sha256=" + sha);
        parts.add("installedPacks=" + count);
        return String.join(" \u00b7 ", parts);
    }

    /** Formats Option A WSI runtime library sentinel check status for an instance. */
    public static String formatWsiSentinelStatus(boolean applicable, List<String> missingLibs) {
        if (!applicable) return "n/a";
        List<String> clean = sanitizeTokenList(missingLibs);
        if (clean.isEmpty()) return "ready";
        return "MISSING(" + String.join(",", clean) + ")";
    }

    /** Detects actionable high-signal diagnostic hints from a snapshot (e.g. Option A missing WSI libs). */
    public static List<String> detectDiagnosticHints(Snapshot snap) {
        if (snap == null || snap.instances.isEmpty()) return Collections.emptyList();
        Set<String> allMissingWsi = new LinkedHashSet<>();
        int affectedInstances = 0;
        for (InstanceSummary inst : snap.instances) {
            if (inst != null && inst.wsiCheckApplicable && !inst.missingWsiLibs.isEmpty()) {
                affectedInstances++;
                allMissingWsi.addAll(inst.missingWsiLibs);
            }
        }
        if (affectedInstances <= 0 || allMissingWsi.isEmpty()) {
            return Collections.emptyList();
        }
        String hint = "Option A WSI sentinel libs missing (" + String.join(", ", allMissingWsi)
            + ") in " + affectedInstances
            + " instance(s): run \"Update Base\" (Instance Settings -> Update Base & Default Config) "
            + "so zero-Nix /run/oronix/gpu Vulkan drivers can load.";
        return Collections.singletonList(hint);
    }

    /* ======================== 4. REPORT BUILDER ======================== */

    public static String buildReport(Snapshot snap) {
        if (snap == null) return "";
        StringBuilder sb = new StringBuilder(4096);
        sb.append("=== Oronix Diagnostics Report (Redacted) ===\n");
        if (!snap.generatedAtUtc.isEmpty()) {
            sb.append("Generated: ").append(snap.generatedAtUtc).append('\n');
        }
        sb.append("App: Oronix v").append(snap.appVersion);
        if (snap.appVersionCode > 0) sb.append(" (code ").append(snap.appVersionCode).append(')');
        sb.append(" · lang=").append(snap.appLang).append('\n');

        sb.append("\n[Device & OS]\n");
        sb.append("Device: ")
            .append(joinNonEmpty(" / ", snap.manufacturer, snap.brand, snap.model))
            .append('\n');
        sb.append("SoC: ").append(snap.socModel.isEmpty() ? "unknown" : snap.socModel)
            .append(" · ABI: ").append(snap.abi).append('\n');
        if (!snap.packagedJanuxAbi.isEmpty() || !snap.supported64BitAbis.isEmpty() || !snap.abiWarning.isEmpty()) {
            sb.append("Runtime ABI: ")
                .append(joinNonEmpty(" · ",
                    snap.packagedJanuxAbi.isEmpty() ? "" : ("janux=" + snap.packagedJanuxAbi),
                    snap.supported64BitAbis.isEmpty() ? "" : ("64-bit ABIs=" + snap.supported64BitAbis),
                    snap.abiWarning.isEmpty() ? "" : ("WARN: " + snap.abiWarning)))
                .append('\n');
        }
        sb.append("Android: ")
            .append(snap.androidRelease.isEmpty() ? "unknown" : snap.androidRelease)
            .append(" (API ").append(snap.sdkInt).append(")\n");
        sb.append("Kernel: ")
            .append(snap.kernelRelease.isEmpty() ? "unknown" : snap.kernelRelease);
        if (!snap.kernelMachine.isEmpty()) sb.append(" (").append(snap.kernelMachine).append(')');
        sb.append('\n');
        sb.append("Memory: ").append(formatBytes(snap.availMemBytes))
            .append(" free / ").append(formatBytes(snap.totalMemBytes))
            .append(" total · Health: ").append(snap.computeHealthLevel)
            .append(" · Thermal: ").append(thermalLabel(snap.thermalStatus)).append('\n');

        sb.append("\n[Graphics & Turnip]\n");
        sb.append("GPU Renderer: ").append(snap.gpuRenderer.isEmpty() ? "unknown" : snap.gpuRenderer);
        if (!snap.recommendedTurnipVariant.isEmpty()) {
            sb.append(" (recommended: ").append(snap.recommendedTurnipVariant).append(')');
        }
        sb.append('\n');
        if (!snap.gpuCatalogV2Status.isEmpty()) {
            sb.append("GPU Catalog v2: ").append(snap.gpuCatalogV2Status).append('\n');
        }
        sb.append("Global GPU State: ").append(snap.globalGpuStateLabel).append('\n');
        sb.append("Wayland GPU Detail: ").append(snap.waylandGpuStatusDetail).append('\n');
        sb.append("Host Turnip: ").append(snap.hostTurnipVersion.isEmpty() ? "not installed" : snap.hostTurnipVersion).append('\n');
        if (!snap.hostDriverV2Meta.isEmpty()) {
            sb.append("Host Driver v2 Meta: ").append(snap.hostDriverV2Meta).append('\n');
        }
        if (!snap.guestGpuStoreStatus.isEmpty()) {
            sb.append("Guest GPU Store (/run/oronix/gpu): ").append(snap.guestGpuStoreStatus).append('\n');
        }
        if (!snap.activeGpuQuirkEnvKeys.isEmpty()) {
            sb.append("Active GPU Quirk Env Keys: ").append(String.join(", ", snap.activeGpuQuirkEnvKeys)).append('\n');
        }
        sb.append("Host Circuit Breaker: ")
            .append(snap.hostTurnipBreakerError.isEmpty() ? "ok" : ("TRIPPED (" + snap.hostTurnipBreakerError + ")"))
            .append('\n');
        if (!snap.hostGpuMode.isEmpty()) {
            sb.append("Host GPU Mode: ").append(snap.hostGpuMode).append('\n');
        }
        if (!snap.gpuVariantWarning.isEmpty()) {
            sb.append("GPU Variant Warning: ").append(snap.gpuVariantWarning).append('\n');
        }
        if (!snap.hostSysVkBreakerError.isEmpty()) {
            sb.append("Host SysVk Circuit Breaker: TRIPPED (").append(snap.hostSysVkBreakerError).append(")\n");
        }
        if (!snap.systemVulkanProbe.isEmpty()) {
            sb.append("System Vulkan Probe: ").append(snap.systemVulkanProbe).append('\n');
        }
        if (!snap.deviceNodeProbes.isEmpty()) {
            sb.append("GPU Device Nodes:\n");
            for (String nodeLine : snap.deviceNodeProbes) {
                if (nodeLine != null && !nodeLine.isEmpty()) {
                    sb.append("  - ").append(nodeLine).append('\n');
                }
            }
        }
        sb.append("Global Zink: ").append(snap.globalZinkEnabled ? "on" : "off")
            .append(" · Custom VK ICD: ").append(snap.customVkIcdSet ? "yes" : "no").append('\n');
        sb.append("Chromium/Electron vGBM: ").append(snap.experimentalVgbmEnabled ? "enabled" : "disabled")
            .append(" (experimental; host dma-heap import: ").append(snap.hostDmaheapImport ? "ok" : "no")
            .append(")\n");
        sb.append("Guest Present Sync: ").append(snap.hostNeedsGuestPresentSync ? "active" : "not needed").append('\n');
        List<String> diagHints = detectDiagnosticHints(snap);
        if (!diagHints.isEmpty()) {
            sb.append("Diagnostic Hints:\n");
            for (String hint : diagHints) {
                sb.append("  - ").append(hint).append('\n');
            }
        }

        sb.append("\n[Security & Compatibility]\n");
        sb.append("Glycin Sandbox Disabled: ").append(snap.compatGlycinDisabled ? "yes" : "no").append('\n');
        sb.append("Browser/Electron Sandbox Disabled: ").append(snap.compatSandboxDisabled ? "yes" : "no").append('\n');
        sb.append("Wayland CLI Clipboard (data_control): ")
            .append(snap.allowDataControl ? "enabled" : "disabled (default)").append('\n');

        sb.append("\n[Reliability & Process Guardrails]\n");
        sb.append("Phantom Process Monitor: ")
            .append(phantomStatusLabel(snap.sdkInt, snap.phantomMonitorSetting)).append('\n');
        sb.append("Child Processes: live=").append(snap.liveChildProcs >= 0 ? Integer.toString(snap.liveChildProcs) : "?")
            .append(" · 30s peak=").append(snap.peakChildProcs >= 0 ? Integer.toString(snap.peakChildProcs) : "?");
        if (ReliabilityLogic.isPhantomCapEnforced(snap.sdkInt, snap.phantomMonitorSetting)) {
            sb.append(" (Android cap: ").append(ReliabilityLogic.PHANTOM_PROCESS_LIMIT).append(')');
        }
        sb.append('\n');
        sb.append("Battery Optimization: ").append(snap.batteryOptIgnored ? "unrestricted" : "optimized").append('\n');
        sb.append("Keep CPU Awake: ").append(snap.keepCpuAwake ? "on" : "off")
            .append(" (wakelock held: ").append(snap.wakeLockHeld ? "yes" : "no").append(")\n");
        sb.append("All Files Access: ").append(snap.allFilesAccessGranted ? "granted" : "not granted").append('\n');
        sb.append("Latest SIGKILL/Exit Incident: ")
            .append(snap.latestIncidentSummary.isEmpty() ? "none" : snap.latestIncidentSummary).append('\n');
        sb.append("Recent App Exits (ApplicationExitInfo): ");
        if (snap.recentAppExits.isEmpty()) {
            sb.append("none\n");
        } else {
            sb.append(snap.recentAppExits.size()).append('\n');
            for (ExitSummary ex : snap.recentAppExits) {
                if (ex == null) continue;
                sb.append("  - ");
                if (!ex.timestampUtc.isEmpty()) sb.append('[').append(ex.timestampUtc).append("] ");
                if (!ex.processTag.isEmpty()) sb.append('[').append(ex.processTag).append("] ");
                sb.append(exitReasonLabel(ex.reason))
                    .append(" (reason=").append(ex.reason)
                    .append(", status=").append(ex.status).append(')');
                if (!ex.description.isEmpty()) sb.append(": ").append(ex.description);
                sb.append('\n');
            }
        }

        sb.append("\n[Network & Mirrors]\n");
        sb.append("Mirror Preset: ").append(snap.mirrorPresetId)
            .append(" · Sync Mirrors: ").append(snap.syncMirrorsEnabled ? "on" : "off").append('\n');
        sb.append("HTTP Proxy: ").append(snap.customProxyEnabled ? "custom (redacted)" : "system/none").append('\n');
        sb.append("GitHub Mirror Mode: ").append(snap.githubMirrorMode)
            .append(" · GitHub Auth: ").append(snap.githubTokenConfigured ? "PAT configured" : "none")
            .append(" · Extra Binary Caches: ").append(snap.extraCachesEnabled ? "enabled" : "disabled").append('\n');

        sb.append("\n[Runtime & Instances]\n");
        sb.append("Services: Wayland=").append(formatWaylandServiceState(snap.waylandRunning, snap.waylandSocketState))
            .append(" · PulseAudio=").append(snap.pulseRunning ? "running" : "stopped")
            .append(" · Gamepad=").append(snap.gamepadRunning ? "running" : "stopped")
            .append(" (").append(snap.connectedGamepadCount).append(" connected)")
            .append(" · Portal=").append(snap.activePortalCount).append(" active").append('\n');
        sb.append("Microphone: ").append(AudioFocusLogic.isEffectiveMicEnabled(snap.micPrefEnabled, snap.recordAudioGranted)
                ? (snap.micFgsDeferred ? "deferred" : (snap.activeRecordStreams ? "recording" : "ready"))
                : (snap.micPrefEnabled ? "no-perm" : "off"))
            .append(" · preset=").append(snap.micPreset)
            .append(" · perm=").append(snap.recordAudioGranted ? "granted" : "denied").append('\n');
        if (!snap.usbBridgeSummary.isEmpty()) {
            sb.append("UsbBridge: ").append(snap.usbBridgeSummary);
            if (snap.usbSdlHidLibusb && !snap.usbBridgeSummary.contains("SDL HID libusb=")) {
                sb.append(" · SDL HID libusb=on");
            }
            sb.append('\n');
        }
        if (!snap.usbStorageSummary.isEmpty()) {
            sb.append("USB Storage (/mnt/usb): ").append(snap.usbStorageSummary).append('\n');
        }
        int totalTerms = snap.runningTerminalCount + snap.runningDedicatedTerminalCount;
        sb.append("Instances: ").append(snap.instances.size()).append(" total, ")
            .append(snap.runningInstanceCount).append(" running · Windows: ").append(snap.openWindowCount)
            .append(" · Apps: ").append(snap.runningAppCount)
            .append(" · Terminals: ").append(totalTerms);
        if (snap.runningDedicatedTerminalCount > 0) {
            sb.append(" (").append(snap.runningTerminalCount).append(" shared, ")
                .append(snap.runningDedicatedTerminalCount).append(" dedicated)");
        }
        sb.append('\n');
        sb.append("Shared /nix Cached Size: ").append(formatBytes(snap.sharedNixSizeBytes)).append('\n');
        if (!snap.bootstrapCacheLabel.isEmpty()) {
            sb.append("Bootstrap Cache: ").append(snap.bootstrapCacheLabel).append('\n');
        }
        for (int i = 0; i < snap.instances.size(); i++) {
            InstanceSummary inst = snap.instances.get(i);
            if (inst == null) continue;
            sb.append("  - #").append(i + 1)
                .append(" [").append(inst.distroLabel).append(" · ").append(inst.backend).append("]")
                .append(" running=").append(inst.running ? "yes" : "no");
            if (inst.running && inst.runtimeProbe != null) {
                String rtLabel = formatInstanceRuntimeProbe(inst.runtimeProbe);
                if (!rtLabel.isEmpty()) {
                    sb.append(" · rt=").append(rtLabel);
                }
            }
            sb.append(" · user=").append(inst.fakeRoot ? "fake-root" : "non-root")
                .append(" · zink=").append(inst.zinkEnabled ? "on" : "off")
                .append(" · gpu=").append(inst.gpuState)
                .append(" · guestTurnip=").append(inst.guestTurnip);
            if (!inst.guestGpuMode.isEmpty() && !inst.guestTurnip.contains("gpuMode=")) {
                sb.append(" · gpuMode=").append(inst.guestGpuMode);
            }
            if (!inst.guestGpuPackId.isEmpty()) {
                sb.append(" · pack=").append(inst.guestGpuPackId);
            }
            if (inst.wsiCheckApplicable) {
                sb.append(" · wsi=").append(formatWsiSentinelStatus(true, inst.missingWsiLibs));
            }
            if (!inst.gpuQuirkEnvKeys.isEmpty()) {
                sb.append(" · quirkEnv=").append(String.join(",", inst.gpuQuirkEnvKeys));
            }
            if (!inst.gpuVariantWarning.isEmpty()) {
                sb.append(" · variantWarn=").append(inst.gpuVariantWarning);
            }
            sb.append(" · apps=").append(inst.appCount >= 0 ? Integer.toString(inst.appCount) : "?")
                .append(" · size=").append(formatBytes(inst.cachedSizeBytes))
                .append(" · binds=").append(inst.bindCount)
                .append(" · sharedSsh=").append(inst.sharedSsh ? "yes" : "no")
                .append(" · proxy=").append(inst.customProxy ? "custom" : "global")
                .append(" · mirror=").append(inst.mirrorMode)
                .append('\n');
        }

        appendLogSection(sb, "Recent Event Logs", snap.eventLogs);
        appendLogSection(sb, "Recent App Logs", snap.appLogs);
        boolean logcatEmpty = snap.nativeLogcat.isEmpty();
        boolean hasWlRing = !snap.waylandNativeLogs.isEmpty();
        if (logcatEmpty && hasWlRing) {
            sb.append("\n[Recent Native/System Logcat]\n");
            sb.append("(empty; logcat unavailable or suppressed by OEM)\n");
            appendLogSection(sb, "Recent Wayland/GPU Native Ring", snap.waylandNativeLogs);
        } else {
            appendLogSection(sb, "Recent Native/System Logcat", snap.nativeLogcat);
            if (hasWlRing && !hasOronixWlLogLine(snap.nativeLogcat)) {
                appendLogSection(sb, "Recent Wayland/GPU Native Ring", snap.waylandNativeLogs);
            }
        }

        return redact(sb.toString());
    }

    /* ======================== 5. CONTRACT_DIAG UPLOAD HELPERS ======================== */

    public static final class UploadResult {
        public final boolean ok;
        public final String code;
        public final String error;
        public final int httpCode;

        public UploadResult(boolean ok, String code, String error, int httpCode) {
            this.ok = ok;
            this.code = code != null ? code : "";
            this.error = error != null ? error : "";
            this.httpCode = httpCode;
        }
    }

    /** Validates an HTTPS-only diagnostics upload URL (no userinfo, whitespace, control chars, or fragment). */
    public static boolean isValidDiagUploadUrl(String raw) {
        return !resolveDiagEndpointUrl(raw).isEmpty();
    }

    /**
     * Normalizes an HTTPS diagnostics upload URL and appends {@code /diag} when no path is given.
     * Returns {@code ""} if invalid or not {@code https://}.
     */
    public static String resolveDiagEndpointUrl(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        if (s.length() <= 8 || s.length() > 512) return "";
        if (!s.regionMatches(true, 0, "https://", 0, 8)) return "";
        s = "https://" + s.substring(8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c <= 0x20 || c >= 0x7f || c == '#' || c == '"' || c == '\'' || c == '@' || c == '\\' || c == '?') {
                return "";
            }
        }
        int slash = s.indexOf('/', 8);
        String authority = slash >= 0 ? s.substring(8, slash) : s.substring(8);
        String path = slash >= 0 ? s.substring(slash) : "";
        if (authority.isEmpty()) return "";
        String host = authority;
        int colon = authority.lastIndexOf(':');
        if (colon >= 0) {
            host = authority.substring(0, colon);
            String portStr = authority.substring(colon + 1);
            if (portStr.isEmpty() || portStr.length() > 5) return "";
            int port;
            try { port = Integer.parseInt(portStr); } catch (NumberFormatException e) { return ""; }
            if (port < 1 || port > 65535) return "";
        }
        if (host.isEmpty() || host.startsWith(".") || host.endsWith(".") || host.contains("..")) return "";
        for (int i = 0; i < host.length(); i++) {
            char c = host.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                || (c >= '0' && c <= '9') || c == '.' || c == '-';
            if (!ok) return "";
        }
        if (path.isEmpty() || "/".equals(path)) {
            return "https://" + authority + "/diag";
        }
        while (path.length() > 1 && path.endsWith("/")) path = path.substring(0, path.length() - 1);
        return "https://" + authority + path;
    }

    /** Strips non-text control chars while keeping LF/TAB so uploads never fail server text validation. */
    static String sanitizeUploadText(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        StringBuilder sb = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == '\r') continue;
            if (c == '\n' || c == '\t' || (c >= 0x20 && c != 0x7f)) {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    public static String truncateForUpload(String report) {
        return truncateForUpload(report, MAX_UPLOAD_BYTES);
    }

    /**
     * Redacts and safely truncates a diagnostics report to at most {@code maxBytes} UTF-8 bytes,
     * preserving the report header + GPU/device-node probe section at the head and newest logs at the tail.
     */
    public static String truncateForUpload(String report, int maxBytes) {
        if (maxBytes <= 0) return "";
        String clean = sanitizeUploadText(redact(report));
        byte[] fullBytes = clean.getBytes(StandardCharsets.UTF_8);
        if (fullBytes.length <= maxBytes) return clean;

        if (maxBytes < 160) {
            return trimPrefixUtf8(clean, maxBytes);
        }

        int logIdx = clean.indexOf("\n[Recent Event Logs");
        if (logIdx < 0) logIdx = clean.indexOf("\n[Recent App Logs");
        if (logIdx < 0) logIdx = clean.indexOf("\n[Recent Native");
        if (logIdx < 0) logIdx = clean.indexOf("\n[Recent Wayland");

        String probeMarker = "\n\n... [truncated 9999999 bytes to fit upload limit; tail logs preserved below] ...\n\n";
        int markerReserve = probeMarker.getBytes(StandardCharsets.UTF_8).length;
        int usable = Math.max(0, maxBytes - markerReserve);

        int maxHeadBytes = (usable * 65) / 100;
        String head;
        if (logIdx > 0) {
            String candidateHead = clean.substring(0, logIdx);
            if (candidateHead.getBytes(StandardCharsets.UTF_8).length <= maxHeadBytes) {
                head = candidateHead;
            } else {
                head = trimPrefixUtf8Line(clean, maxHeadBytes);
            }
        } else {
            head = trimPrefixUtf8Line(clean, usable / 2);
        }

        int headByteLen = head.getBytes(StandardCharsets.UTF_8).length;
        int tailBudget = Math.max(0, maxBytes - headByteLen - markerReserve);
        String tail = tailBudget > 0 ? trimSuffixUtf8Line(clean, tailBudget, head.length()) : "";
        int omitted = Math.max(1, fullBytes.length - headByteLen - tail.getBytes(StandardCharsets.UTF_8).length);
        String marker = "\n\n... [truncated " + omitted + " bytes to fit upload limit; tail logs preserved below] ...\n\n";
        String out = head + marker + tail;
        if (out.getBytes(StandardCharsets.UTF_8).length > maxBytes) {
            int rem = Math.max(0, maxBytes - headByteLen - marker.getBytes(StandardCharsets.UTF_8).length);
            tail = trimSuffixUtf8(clean, rem, head.length());
            out = head + marker + tail;
        }
        if (out.getBytes(StandardCharsets.UTF_8).length > maxBytes) {
            out = trimPrefixUtf8(out, maxBytes);
        }
        return out;
    }

    private static String trimPrefixUtf8Line(String s, int maxBytes) {
        String pre = trimPrefixUtf8(s, maxBytes);
        int nl = pre.lastIndexOf('\n');
        return nl > pre.length() / 2 ? pre.substring(0, nl) : pre;
    }

    private static String trimPrefixUtf8(String s, int maxBytes) {
        if (maxBytes <= 0 || s.isEmpty()) return "";
        int bytes = 0;
        int i = 0;
        while (i < s.length()) {
            int cp = s.codePointAt(i);
            int charCount = Character.charCount(cp);
            int cpBytes = utf8Length(cp);
            if (bytes + cpBytes > maxBytes) break;
            bytes += cpBytes;
            i += charCount;
        }
        return s.substring(0, i);
    }

    private static String trimSuffixUtf8Line(String s, int maxBytes, int minStartIdx) {
        String suf = trimSuffixUtf8(s, maxBytes, minStartIdx);
        int nl = suf.indexOf('\n');
        return (nl >= 0 && nl + 1 < suf.length() && nl < suf.length() / 2) ? suf.substring(nl + 1) : suf;
    }

    private static String trimSuffixUtf8(String s, int maxBytes, int minStartIdx) {
        if (maxBytes <= 0 || s.length() <= minStartIdx) return "";
        int bytes = 0;
        int i = s.length();
        while (i > minStartIdx) {
            int cp = s.codePointBefore(i);
            int charCount = Character.charCount(cp);
            int cpBytes = utf8Length(cp);
            if (bytes + cpBytes > maxBytes) break;
            bytes += cpBytes;
            i -= charCount;
        }
        return s.substring(i);
    }

    private static int utf8Length(int cp) {
        if (cp < 0x80) return 1;
        if (cp < 0x800) return 2;
        if (cp < 0x10000) return 3;
        return 4;
    }

    public static boolean isValidDiagCode(String code) {
        return code != null && DIAG_CODE_PATTERN.matcher(code.trim()).matches();
    }

    /** Parses a {@code POST /diag} JSON response ({@code {"ok":true,"code":"OX-XXXX"}} or {@code {"ok":false,"error":"..."}}). */
    public static UploadResult parseDiagUploadResponse(int httpCode, String body) {
        boolean parsedOk = false;
        String code = "";
        String error = "";
        if (body != null && !body.trim().isEmpty()) {
            try {
                JsonStream js = new JsonStream(new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)));
                if (js.peekNonWs() == '{') {
                    js.expect('{');
                    while (!js.tryConsume('}')) {
                        String k = js.readString();
                        js.expect(':');
                        if ("ok".equals(k)) {
                            parsedOk = js.readBooleanOrSkip();
                        } else if ("code".equals(k)) {
                            code = js.peekNonWs() == '"' ? js.readString().trim() : "";
                            if (code.isEmpty() && js.peekNonWs() != ',' && js.peekNonWs() != '}') js.skipValue(0);
                        } else if ("error".equals(k)) {
                            error = js.peekNonWs() == '"' ? js.readString().trim() : "";
                            if (error.isEmpty() && js.peekNonWs() != ',' && js.peekNonWs() != '}') js.skipValue(0);
                        } else {
                            js.skipValue(0);
                        }
                        if (!js.tryConsume(',')) { js.expect('}'); break; }
                    }
                }
            } catch (IOException ignored) {}
        }
        if (httpCode >= 200 && httpCode < 300 && parsedOk && isValidDiagCode(code)) {
            return new UploadResult(true, code, "", httpCode);
        }
        if (!error.isEmpty()) {
            return new UploadResult(false, "", error, httpCode);
        }
        if (httpCode == 429) return new UploadResult(false, "", "rate_limited", httpCode);
        if (httpCode == 413) return new UploadResult(false, "", "too_large", httpCode);
        if (httpCode == 404) return new UploadResult(false, "", "disabled", httpCode);
        if (httpCode == 400 || httpCode == 415) return new UploadResult(false, "", "invalid_report", httpCode);
        if (httpCode >= 200 && httpCode < 300) return new UploadResult(false, "", "invalid_response", httpCode);
        return new UploadResult(false, "", "http_" + httpCode, httpCode);
    }

    private static boolean hasOronixWlLogLine(List<String> lines) {
        for (String line : lines) {
            if (line != null && line.contains("OronixWL")) return true;
        }
        return false;
    }

    private static void appendLogSection(StringBuilder sb, String title, List<String> lines) {
        sb.append('\n').append('[').append(title);
        if (!lines.isEmpty()) sb.append(" (").append(lines.size()).append(" lines)");
        sb.append("]\n");
        if (lines.isEmpty()) {
            sb.append("(empty)\n");
            return;
        }
        for (String line : lines) {
            if (line == null) continue;
            sb.append(line).append('\n');
        }
    }

    private static String joinNonEmpty(String sep, String... parts) {
        StringBuilder sb = new StringBuilder();
        for (String p : parts) {
            if (p == null) continue;
            String t = p.trim();
            if (t.isEmpty()) continue;
            if (sb.length() > 0) sb.append(sep);
            sb.append(t);
        }
        return sb.length() > 0 ? sb.toString() : "unknown";
    }

    private static String nn(String s, String fallback) {
        if (s == null) return fallback;
        String t = s.trim();
        return t.isEmpty() ? fallback : t;
    }

    private static String shortShaPrefix(String raw) {
        if (raw == null) return "";
        String s = raw.trim().toLowerCase(Locale.ROOT);
        if (s.isEmpty()) return "";
        return s.length() > 12 ? s.substring(0, 12) : s;
    }

    private static List<String> sanitizeTokenList(List<String> in) {
        if (in == null || in.isEmpty()) return Collections.emptyList();
        List<String> out = new ArrayList<>(in.size());
        Set<String> seen = new LinkedHashSet<>();
        for (String item : in) {
            if (item == null) continue;
            String t = item.trim();
            if (!t.isEmpty() && seen.add(t)) out.add(t);
        }
        return out.isEmpty() ? Collections.emptyList() : Collections.unmodifiableList(out);
    }

    private static <T> List<T> immList(List<T> in) {
        if (in == null || in.isEmpty()) return Collections.emptyList();
        return Collections.unmodifiableList(new ArrayList<>(in));
    }
}
