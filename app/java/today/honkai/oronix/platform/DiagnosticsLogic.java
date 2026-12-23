package today.honkai.oronix.platform;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Pure-JVM diagnostics redaction, report assembly, and TermServer WebSocket Origin validation
 * (zero android.* or org.json.* dependencies so it runs directly under {@code make test-java}).
 */
public final class DiagnosticsLogic {
    private DiagnosticsLogic() {}

    private static final String REDACTED = "<redacted>";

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

        public InstanceSummary(String distroLabel, String backend, boolean fakeRoot, boolean zinkEnabled,
                               boolean running, String gpuState, String guestTurnip,
                               int appCount, long cachedSizeBytes, int bindCount,
                               boolean sharedSsh, boolean customProxy, String mirrorMode) {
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
        }
    }

    public static final class ExitSummary {
        public final String timestampUtc;
        public final int reason;
        public final int status;
        public final String description;

        public ExitSummary(String timestampUtc, int reason, int status, String description) {
            this.timestampUtc = nn(timestampUtc, "");
            this.reason = reason;
            this.status = status;
            this.description = nn(description, "");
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
        public final String globalGpuStateLabel;
        public final String waylandGpuStatusDetail;
        public final String hostTurnipVersion;
        public final String hostTurnipBreakerError;
        public final boolean globalZinkEnabled;
        public final boolean customVkIcdSet;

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
        public final boolean extraCachesEnabled;

        public final boolean waylandRunning;
        public final boolean pulseRunning;
        public final boolean gamepadRunning;
        public final int connectedGamepadCount;
        public final int activePortalCount;
        public final int runningInstanceCount;
        public final int openWindowCount;
        public final int runningAppCount;
        public final int runningTerminalCount;
        public final long sharedNixSizeBytes;
        public final List<InstanceSummary> instances;

        public final List<String> eventLogs;
        public final List<String> appLogs;
        public final List<String> nativeLogcat;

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
            this.globalGpuStateLabel = nn(b.globalGpuStateLabel, "unknown");
            this.waylandGpuStatusDetail = nn(b.waylandGpuStatusDetail, "unknown");
            this.hostTurnipVersion = nn(b.hostTurnipVersion, "");
            this.hostTurnipBreakerError = nn(b.hostTurnipBreakerError, "");
            this.globalZinkEnabled = b.globalZinkEnabled;
            this.customVkIcdSet = b.customVkIcdSet;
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
            this.extraCachesEnabled = b.extraCachesEnabled;
            this.waylandRunning = b.waylandRunning;
            this.pulseRunning = b.pulseRunning;
            this.gamepadRunning = b.gamepadRunning;
            this.connectedGamepadCount = Math.max(0, b.connectedGamepadCount);
            this.activePortalCount = Math.max(0, b.activePortalCount);
            this.runningInstanceCount = Math.max(0, b.runningInstanceCount);
            this.openWindowCount = Math.max(0, b.openWindowCount);
            this.runningAppCount = Math.max(0, b.runningAppCount);
            this.runningTerminalCount = Math.max(0, b.runningTerminalCount);
            this.sharedNixSizeBytes = b.sharedNixSizeBytes;
            this.instances = immList(b.instances);
            this.eventLogs = immList(b.eventLogs);
            this.appLogs = immList(b.appLogs);
            this.nativeLogcat = immList(b.nativeLogcat);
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
            private String globalGpuStateLabel = "";
            private String waylandGpuStatusDetail = "";
            private String hostTurnipVersion = "";
            private String hostTurnipBreakerError = "";
            private boolean globalZinkEnabled;
            private boolean customVkIcdSet;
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
            private boolean extraCachesEnabled;
            private boolean waylandRunning;
            private boolean pulseRunning;
            private boolean gamepadRunning;
            private int connectedGamepadCount;
            private int activePortalCount;
            private int runningInstanceCount;
            private int openWindowCount;
            private int runningAppCount;
            private int runningTerminalCount;
            private long sharedNixSizeBytes = -1L;
            private List<InstanceSummary> instances;
            private List<String> eventLogs;
            private List<String> appLogs;
            private List<String> nativeLogcat;

            public Builder generatedAtUtc(String v) { this.generatedAtUtc = v; return this; }
            public Builder appVersion(String v) { this.appVersion = v; return this; }
            public Builder appVersionCode(int v) { this.appVersionCode = v; return this; }
            public Builder appLang(String v) { this.appLang = v; return this; }
            public Builder manufacturer(String v) { this.manufacturer = v; return this; }
            public Builder brand(String v) { this.brand = v; return this; }
            public Builder model(String v) { this.model = v; return this; }
            public Builder socModel(String v) { this.socModel = v; return this; }
            public Builder abi(String v) { this.abi = v; return this; }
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
            public Builder globalGpuStateLabel(String v) { this.globalGpuStateLabel = v; return this; }
            public Builder waylandGpuStatusDetail(String v) { this.waylandGpuStatusDetail = v; return this; }
            public Builder hostTurnipVersion(String v) { this.hostTurnipVersion = v; return this; }
            public Builder hostTurnipBreakerError(String v) { this.hostTurnipBreakerError = v; return this; }
            public Builder globalZinkEnabled(boolean v) { this.globalZinkEnabled = v; return this; }
            public Builder customVkIcdSet(boolean v) { this.customVkIcdSet = v; return this; }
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
            public Builder extraCachesEnabled(boolean v) { this.extraCachesEnabled = v; return this; }
            public Builder waylandRunning(boolean v) { this.waylandRunning = v; return this; }
            public Builder pulseRunning(boolean v) { this.pulseRunning = v; return this; }
            public Builder gamepadRunning(boolean v) { this.gamepadRunning = v; return this; }
            public Builder connectedGamepadCount(int v) { this.connectedGamepadCount = v; return this; }
            public Builder activePortalCount(int v) { this.activePortalCount = v; return this; }
            public Builder runningInstanceCount(int v) { this.runningInstanceCount = v; return this; }
            public Builder openWindowCount(int v) { this.openWindowCount = v; return this; }
            public Builder runningAppCount(int v) { this.runningAppCount = v; return this; }
            public Builder runningTerminalCount(int v) { this.runningTerminalCount = v; return this; }
            public Builder sharedNixSizeBytes(long v) { this.sharedNixSizeBytes = v; return this; }
            public Builder instances(List<InstanceSummary> v) { this.instances = v; return this; }
            public Builder eventLogs(List<String> v) { this.eventLogs = v; return this; }
            public Builder appLogs(List<String> v) { this.appLogs = v; return this; }
            public Builder nativeLogcat(List<String> v) { this.nativeLogcat = v; return this; }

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
        out = HOME_USER_PATH.matcher(out).replaceAll("$1" + REDACTED);
        out = STORAGE_EMULATED_PATH.matcher(out).replaceAll("$1" + REDACTED);
        out = STORAGE_SD_UUID_PATH.matcher(out).replaceAll("$1" + REDACTED);
        out = SDCARD_PATH.matcher(out).replaceAll("$1" + REDACTED);
        out = DATA_MEDIA_PATH.matcher(out).replaceAll("$1" + REDACTED);
        return out;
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

    public static String formatBytes(long bytes) {
        if (bytes < 0L) return "unknown";
        if (bytes < 1024L) return bytes + " B";
        if (bytes < 1024L * 1024L) return String.format(Locale.US, "%.0f KiB", bytes / 1024.0);
        if (bytes < 1024L * 1024L * 1024L) return String.format(Locale.US, "%.1f MiB", bytes / (1024.0 * 1024.0));
        return String.format(Locale.US, "%.2f GiB", bytes / (1024.0 * 1024.0 * 1024.0));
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
        sb.append("Global GPU State: ").append(snap.globalGpuStateLabel).append('\n');
        sb.append("Wayland GPU Detail: ").append(snap.waylandGpuStatusDetail).append('\n');
        sb.append("Host Turnip: ").append(snap.hostTurnipVersion.isEmpty() ? "not installed" : snap.hostTurnipVersion).append('\n');
        sb.append("Host Circuit Breaker: ")
            .append(snap.hostTurnipBreakerError.isEmpty() ? "ok" : ("TRIPPED (" + snap.hostTurnipBreakerError + ")"))
            .append('\n');
        sb.append("Global Zink: ").append(snap.globalZinkEnabled ? "on" : "off")
            .append(" · Custom VK ICD: ").append(snap.customVkIcdSet ? "yes" : "no").append('\n');

        sb.append("\n[Security & Compatibility]\n");
        sb.append("Glycin Sandbox Disabled: ").append(snap.compatGlycinDisabled ? "yes" : "no").append('\n');
        sb.append("Browser/Electron Sandbox Disabled: ").append(snap.compatSandboxDisabled ? "yes" : "no").append('\n');
        sb.append("Wayland CLI Clipboard (data_control): ")
            .append(snap.allowDataControl ? "enabled" : "disabled (default)").append('\n');

        sb.append("\n[Reliability & Process Guardrails]\n");
        sb.append("Phantom Process Monitor: ")
            .append(phantomStatusLabel(snap.sdkInt, snap.phantomMonitorSetting)).append('\n');
        sb.append("Child Processes: live=").append(snap.liveChildProcs >= 0 ? Integer.toString(snap.liveChildProcs) : "?")
            .append(" · 30s peak=").append(snap.peakChildProcs >= 0 ? Integer.toString(snap.peakChildProcs) : "?")
            .append(" (Android cap: ").append(ReliabilityLogic.PHANTOM_PROCESS_LIMIT).append(")\n");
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
            .append(" · Extra Binary Caches: ").append(snap.extraCachesEnabled ? "enabled" : "disabled").append('\n');

        sb.append("\n[Runtime & Instances]\n");
        sb.append("Services: Wayland=").append(snap.waylandRunning ? "running" : "stopped")
            .append(" · PulseAudio=").append(snap.pulseRunning ? "running" : "stopped")
            .append(" · Gamepad=").append(snap.gamepadRunning ? "running" : "stopped")
            .append(" (").append(snap.connectedGamepadCount).append(" connected)")
            .append(" · Portal=").append(snap.activePortalCount).append(" active").append('\n');
        sb.append("Instances: ").append(snap.instances.size()).append(" total, ")
            .append(snap.runningInstanceCount).append(" running · Windows: ").append(snap.openWindowCount)
            .append(" · Apps: ").append(snap.runningAppCount)
            .append(" · Terminals: ").append(snap.runningTerminalCount).append('\n');
        sb.append("Shared /nix Cached Size: ").append(formatBytes(snap.sharedNixSizeBytes)).append('\n');
        for (int i = 0; i < snap.instances.size(); i++) {
            InstanceSummary inst = snap.instances.get(i);
            if (inst == null) continue;
            sb.append("  - #").append(i + 1)
                .append(" [").append(inst.distroLabel).append(" · ").append(inst.backend).append("]")
                .append(" running=").append(inst.running ? "yes" : "no")
                .append(" · user=").append(inst.fakeRoot ? "fake-root" : "non-root")
                .append(" · zink=").append(inst.zinkEnabled ? "on" : "off")
                .append(" · gpu=").append(inst.gpuState)
                .append(" · guestTurnip=").append(inst.guestTurnip)
                .append(" · apps=").append(inst.appCount >= 0 ? Integer.toString(inst.appCount) : "?")
                .append(" · size=").append(formatBytes(inst.cachedSizeBytes))
                .append(" · binds=").append(inst.bindCount)
                .append(" · sharedSsh=").append(inst.sharedSsh ? "yes" : "no")
                .append(" · proxy=").append(inst.customProxy ? "custom" : "global")
                .append(" · mirror=").append(inst.mirrorMode)
                .append('\n');
        }

        appendLogSection(sb, "Recent Event Logs", snap.eventLogs);
        appendLogSection(sb, "Recent App Logs", snap.appLogs);
        appendLogSection(sb, "Recent Native/System Logcat", snap.nativeLogcat);

        return redact(sb.toString());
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

    private static <T> List<T> immList(List<T> in) {
        if (in == null || in.isEmpty()) return Collections.emptyList();
        return Collections.unmodifiableList(new ArrayList<>(in));
    }
}
