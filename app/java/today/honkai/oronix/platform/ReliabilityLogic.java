package today.honkai.oronix.platform;

import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure-JVM reliability heuristics for rc=137 (SIGKILL) diagnosis, battery-whitelist gating,
 * /proc/meminfo & nix-collect-garbage output parsing, and post-delete GC reclaim mode selection.
 *
 * Intentionally has zero android.* or org.json.* imports so it runs directly under `make test`.
 */
public final class ReliabilityLogic {
    private ReliabilityLogic() {}

    enum Verdict {
        USER_STOPPED,
        PHANTOM_PROCESS_LIKELY,
        OOM_LMKD_LIKELY,
        OEM_BG_KILL,
        OEM_WAKELOCK_KILL,
        OEM_SWIPE_FORCE_STOP,
        SIGKILL_UNKNOWN
    }

    enum Confidence {
        HIGH,
        MEDIUM,
        LOW
    }

    public enum GcMode {
        NONE,
        NIX_GC,
        WIPE_EMPTY_STORE
    }

    enum AppExitHint {
        NONE,
        OOM,
        BATTERY_OR_FREEZER,
        OEM_BG_KILL,
        OEM_WAKELOCK_KILL,
        OEM_SWIPE_FORCE_STOP
    }

    static final class AppExitRecord {
        final String processName;
        final long timestamp;
        final int reason;
        final int status;
        final String description;

        AppExitRecord(String processName, long timestamp, int reason, int status, String description) {
            this.processName = processName != null ? processName.trim() : "";
            this.timestamp = timestamp;
            this.reason = reason;
            this.status = status;
            this.description = description != null ? description.trim() : "";
        }
    }

    static final class AppExitSelection {
        final long newestMainExitTs;
        final AppExitRecord selectedRecord;
        final AppExitHint hint;

        AppExitSelection(long newestMainExitTs, AppExitRecord selectedRecord, AppExitHint hint) {
            this.newestMainExitTs = newestMainExitTs;
            this.selectedRecord = selectedRecord;
            this.hint = hint != null ? hint : AppExitHint.NONE;
        }
    }

    enum ComputeHealth {
        OK,
        WARM,
        THROTTLING,
        LOW_RAM
    }

    static final int THERMAL_UNKNOWN = -1;
    static final int THERMAL_NONE = 0;
    static final int THERMAL_LIGHT = 1;
    static final int THERMAL_MODERATE = 2;
    static final int THERMAL_SEVERE = 3;
    static final int THERMAL_CRITICAL = 4;
    static final int THERMAL_EMERGENCY = 5;
    static final int THERMAL_SHUTDOWN = 6;

    public static final class ComputeStatus {
        final ComputeHealth level;
        final int thermalStatus;
        final long availMemBytes;
        final long totalMemBytes;
        final boolean lowRam;
        final boolean thermalThrottling;
        final boolean thermalWarm;

        ComputeStatus(ComputeHealth level, int thermalStatus, long availMemBytes,
                      long totalMemBytes, boolean lowRam, boolean thermalThrottling,
                      boolean thermalWarm) {
            this.level = level != null ? level : ComputeHealth.OK;
            this.thermalStatus = thermalStatus;
            this.availMemBytes = availMemBytes;
            this.totalMemBytes = totalMemBytes;
            this.lowRam = lowRam;
            this.thermalThrottling = thermalThrottling;
            this.thermalWarm = thermalWarm;
        }

        boolean shouldWarn() {
            return lowRam || thermalThrottling;
        }
    }

    static final int PHANTOM_SETTING_UNKNOWN = -1;
    static final int PHANTOM_SETTING_DISABLED = 0;
    static final int PHANTOM_SETTING_ENABLED_OR_DEFAULT = 1;
    static final int PHANTOM_PROCESS_LIMIT = 32;
    static final String PHANTOM_SETTING_KEY = "settings_enable_monitor_phantom_procs";
    static final String PHANTOM_FFLAG_PROP_KEY = "persist.sys.fflag.override." + PHANTOM_SETTING_KEY;

    /* Android ApplicationExitInfo.REASON_* numeric values (kept pure-JVM). */
    static final int EXIT_REASON_UNKNOWN = 0;
    static final int EXIT_REASON_EXIT_SELF = 1;
    static final int EXIT_REASON_SIGNALED = 2;
    static final int EXIT_REASON_LOW_MEMORY = 3;
    static final int EXIT_REASON_CRASH = 4;
    static final int EXIT_REASON_CRASH_NATIVE = 5;
    static final int EXIT_REASON_ANR = 6;
    static final int EXIT_REASON_EXCESSIVE_RESOURCE_USAGE = 9;
    static final int EXIT_REASON_USER_REQUESTED = 10;
    static final int EXIT_REASON_USER_STOPPED = 11;
    static final int EXIT_REASON_OTHER = 13;
    static final int EXIT_REASON_FREEZER = 14;

    private static final long MIB = 1024L * 1024L;
    private static final long LOW_MEM_256_MIB = 256L * MIB;
    private static final long LOW_MEM_512_MIB = 512L * MIB;

    private static final Pattern ANSI_CSI = Pattern.compile("\u001b\\[[0-9;?]*[ -/]*[@-~]");
    private static final Pattern NIX_GC_SUMMARY = Pattern.compile(
        "(?i)(\\d+)\\s+store\\s+paths?\\s+deleted,\\s*([0-9]+(?:\\.[0-9]+)?)\\s*(TiB|GiB|MiB|KiB|TB|GB|MB|KB|B)\\s+freed");

    private static final String[] OOM_TEXT_MARKERS = {
        "out of memory",
        "cannot allocate memory",
        "std::bad_alloc",
        "memory allocation of",
        "oom-killer"
    };

    static final class KillContext {
        final int sdkInt;
        final int exitCode;
        final boolean wasSignaled;
        final boolean interactiveShell;
        final boolean userInitiated;
        final boolean appInBackground;
        final boolean batteryOptIgnored;
        final int phantomMonitorSetting;
        final int currentChildProcs;
        final int peakChildProcsRecent;
        final long availMemBytes;
        final long minAvailMemRecentBytes;
        final long totalMemBytes;
        final long lowMemThresholdBytes;
        final boolean amLowMemory;
        final boolean recentTrimCritical;
        final String outputTail;

        KillContext(int sdkInt, int exitCode, boolean wasSignaled, boolean interactiveShell,
                    boolean userInitiated, boolean appInBackground, boolean batteryOptIgnored,
                    int phantomMonitorSetting, int currentChildProcs, int peakChildProcsRecent,
                    long availMemBytes, long minAvailMemRecentBytes, long totalMemBytes,
                    long lowMemThresholdBytes, boolean amLowMemory, boolean recentTrimCritical,
                    String outputTail) {
            this.sdkInt = sdkInt;
            this.exitCode = exitCode;
            this.wasSignaled = wasSignaled;
            this.interactiveShell = interactiveShell;
            this.userInitiated = userInitiated;
            this.appInBackground = appInBackground;
            this.batteryOptIgnored = batteryOptIgnored;
            this.phantomMonitorSetting = phantomMonitorSetting;
            this.currentChildProcs = currentChildProcs;
            this.peakChildProcsRecent = peakChildProcsRecent;
            this.availMemBytes = availMemBytes;
            this.minAvailMemRecentBytes = minAvailMemRecentBytes;
            this.totalMemBytes = totalMemBytes;
            this.lowMemThresholdBytes = lowMemThresholdBytes;
            this.amLowMemory = amLowMemory;
            this.recentTrimCritical = recentTrimCritical;
            this.outputTail = outputTail != null ? outputTail : "";
        }

        static Builder builder() {
            return new Builder();
        }

        static final class Builder {
            private int sdkInt = 34;
            private int exitCode = 137;
            private boolean wasSignaled = true;
            private boolean interactiveShell;
            private boolean userInitiated;
            private boolean appInBackground;
            private boolean batteryOptIgnored;
            private int phantomMonitorSetting = PHANTOM_SETTING_UNKNOWN;
            private int currentChildProcs = -1;
            private int peakChildProcsRecent = -1;
            private long availMemBytes = -1L;
            private long minAvailMemRecentBytes = -1L;
            private long totalMemBytes = -1L;
            private long lowMemThresholdBytes = -1L;
            private boolean amLowMemory;
            private boolean recentTrimCritical;
            private String outputTail = "";

            Builder sdkInt(int v) { this.sdkInt = v; return this; }
            Builder exitCode(int v) { this.exitCode = v; return this; }
            Builder wasSignaled(boolean v) { this.wasSignaled = v; return this; }
            Builder interactiveShell(boolean v) { this.interactiveShell = v; return this; }
            Builder userInitiated(boolean v) { this.userInitiated = v; return this; }
            Builder appInBackground(boolean v) { this.appInBackground = v; return this; }
            Builder batteryOptIgnored(boolean v) { this.batteryOptIgnored = v; return this; }
            Builder phantomMonitorSetting(int v) { this.phantomMonitorSetting = v; return this; }
            Builder currentChildProcs(int v) { this.currentChildProcs = v; return this; }
            Builder peakChildProcsRecent(int v) { this.peakChildProcsRecent = v; return this; }
            Builder availMemBytes(long v) { this.availMemBytes = v; return this; }
            Builder minAvailMemRecentBytes(long v) { this.minAvailMemRecentBytes = v; return this; }
            Builder totalMemBytes(long v) { this.totalMemBytes = v; return this; }
            Builder lowMemThresholdBytes(long v) { this.lowMemThresholdBytes = v; return this; }
            Builder amLowMemory(boolean v) { this.amLowMemory = v; return this; }
            Builder recentTrimCritical(boolean v) { this.recentTrimCritical = v; return this; }
            Builder outputTail(String v) { this.outputTail = v != null ? v : ""; return this; }

            KillContext build() {
                return new KillContext(sdkInt, exitCode, wasSignaled, interactiveShell, userInitiated,
                    appInBackground, batteryOptIgnored, phantomMonitorSetting, currentChildProcs,
                    peakChildProcsRecent, availMemBytes, minAvailMemRecentBytes, totalMemBytes,
                    lowMemThresholdBytes, amLowMemory, recentTrimCritical, outputTail);
            }
        }
    }

    public static final class Diagnosis {
        final Verdict verdict;
        final Confidence confidence;
        final boolean showPhantomFix;
        final boolean useLegacyApi31Adb;
        final boolean showBatteryOptFix;
        final boolean showOomTips;
        final int peakProcs;
        final long effAvailBytes;
        final long totalMemBytes;
        final String telemetrySummary;

        Diagnosis(Verdict verdict, Confidence confidence, boolean showPhantomFix,
                  boolean useLegacyApi31Adb, boolean showBatteryOptFix, boolean showOomTips,
                  int peakProcs, long effAvailBytes, long totalMemBytes, String telemetrySummary) {
            this.verdict = verdict;
            this.confidence = confidence;
            this.showPhantomFix = showPhantomFix;
            this.useLegacyApi31Adb = useLegacyApi31Adb;
            this.showBatteryOptFix = showBatteryOptFix;
            this.showOomTips = showOomTips;
            this.peakProcs = peakProcs;
            this.effAvailBytes = effAvailBytes;
            this.totalMemBytes = totalMemBytes;
            this.telemetrySummary = telemetrySummary != null ? telemetrySummary : "";
        }
    }

    static final class MemInfo {
        final long memTotalKb;
        final long memAvailableKb;
        final long memFreeKb;
        final long buffersKb;
        final long cachedKb;
        final long swapTotalKb;
        final long swapFreeKb;

        MemInfo(long memTotalKb, long memAvailableKb, long memFreeKb, long buffersKb,
                long cachedKb, long swapTotalKb, long swapFreeKb) {
            this.memTotalKb = memTotalKb;
            this.memAvailableKb = memAvailableKb;
            this.memFreeKb = memFreeKb;
            this.buffersKb = buffersKb;
            this.cachedKb = cachedKb;
            this.swapTotalKb = swapTotalKb;
            this.swapFreeKb = swapFreeKb;
        }

        long totalBytes() {
            return memTotalKb > 0L ? memTotalKb * 1024L : -1L;
        }

        long availableBytes() {
            if (memAvailableKb >= 0L) return memAvailableKb * 1024L;
            if (memFreeKb >= 0L) {
                long sum = memFreeKb + Math.max(0L, buffersKb) + Math.max(0L, cachedKb);
                return sum * 1024L;
            }
            return -1L;
        }
    }

    public static final class NixGcSummary {
        public final boolean parsed;
        public final int deletedPaths;
        public final long freedBytes;

        public NixGcSummary(boolean parsed, int deletedPaths, long freedBytes) {
            this.parsed = parsed;
            this.deletedPaths = deletedPaths;
            this.freedBytes = freedBytes;
        }
    }

    static String stripAnsi(String s) {
        if (s == null || s.isEmpty()) return "";
        return ANSI_CSI.matcher(s).replaceAll("");
    }

    static boolean hasOomText(String outputTail) {
        if (outputTail == null || outputTail.isEmpty()) return false;
        String lower = stripAnsi(outputTail).toLowerCase(Locale.ROOT);
        for (String marker : OOM_TEXT_MARKERS) {
            if (lower.contains(marker)) return true;
        }
        return false;
    }

    private static long minPositive(long a, long b) {
        if (a > 0L && b > 0L) return Math.min(a, b);
        if (a > 0L) return a;
        if (b > 0L) return b;
        return -1L;
    }

    static Diagnosis diagnoseSigkill(KillContext c) {
        if (c == null) {
            return new Diagnosis(Verdict.SIGKILL_UNKNOWN, Confidence.LOW,
                false, false, false, false, -1, -1L, -1L, "");
        }

        int peakProcs = Math.max(c.currentChildProcs, c.peakChildProcsRecent);
        long effAvail = minPositive(c.availMemBytes, c.minAvailMemRecentBytes);
        double availPct = (effAvail > 0L && c.totalMemBytes > 0L)
            ? ((effAvail * 100.0) / c.totalMemBytes)
            : -1.0;

        String telemetry = formatTelemetryLine(
            c.sdkInt, peakProcs, effAvail, c.totalMemBytes, c.phantomMonitorSetting,
            c.appInBackground, c.batteryOptIgnored, c.amLowMemory, c.recentTrimCritical);

        if (c.userInitiated) {
            return new Diagnosis(Verdict.USER_STOPPED, Confidence.HIGH,
                false, false, false, false, peakProcs, effAvail, c.totalMemBytes, telemetry);
        }
        if (c.interactiveShell && !c.wasSignaled && c.exitCode == 137) {
            return new Diagnosis(Verdict.USER_STOPPED, Confidence.MEDIUM,
                false, false, false, false, peakProcs, effAvail, c.totalMemBytes, telemetry);
        }

        int oomScore = 0;
        if (hasOomText(c.outputTail)) oomScore += 4;
        if (c.amLowMemory || c.recentTrimCritical) oomScore += 3;
        if (effAvail > 0L) {
            if (c.lowMemThresholdBytes > 0L && effAvail <= c.lowMemThresholdBytes) {
                oomScore += 3;
            } else if (c.lowMemThresholdBytes > 0L && effAvail <= (c.lowMemThresholdBytes * 3L) / 2L) {
                oomScore += 2;
            } else if (effAvail < LOW_MEM_256_MIB || (availPct >= 0.0 && availPct < 7.0)) {
                oomScore += 2;
            } else if (effAvail < LOW_MEM_512_MIB || (availPct >= 0.0 && availPct < 12.0)) {
                oomScore += 1;
            }
        }

        int phantomScore = 0;
        boolean phantomBlocked = c.sdkInt < 31
            || (c.sdkInt >= 32 && c.phantomMonitorSetting == PHANTOM_SETTING_DISABLED);
        if (!phantomBlocked) {
            if (peakProcs >= 28) {
                phantomScore += 4;
            } else if (peakProcs >= 16) {
                phantomScore += 2;
            } else if (c.appInBackground && peakProcs >= 8) {
                phantomScore += 2;
            } else if (peakProcs >= 12 && oomScore == 0) {
                phantomScore += 1;
            }
        }

        final Verdict verdict;
        final Confidence confidence;
        if (oomScore >= 3 && oomScore > phantomScore) {
            verdict = Verdict.OOM_LMKD_LIKELY;
            confidence = oomScore >= 4 ? Confidence.HIGH : Confidence.MEDIUM;
        } else if (phantomScore >= 4 && phantomScore > oomScore) {
            verdict = Verdict.PHANTOM_PROCESS_LIKELY;
            confidence = oomScore == 0 ? Confidence.HIGH : Confidence.MEDIUM;
        } else if (oomScore >= 2 && phantomScore == 0) {
            verdict = Verdict.OOM_LMKD_LIKELY;
            confidence = Confidence.MEDIUM;
        } else if (phantomScore >= 2 && oomScore == 0) {
            verdict = Verdict.PHANTOM_PROCESS_LIKELY;
            confidence = Confidence.MEDIUM;
        } else {
            verdict = Verdict.SIGKILL_UNKNOWN;
            confidence = Confidence.LOW;
        }

        boolean showPhantomFix = c.sdkInt >= 31 && c.phantomMonitorSetting != PHANTOM_SETTING_DISABLED;
        boolean useLegacyApi31Adb = c.sdkInt == 31;
        boolean showBatteryOptFix = !c.batteryOptIgnored;
        boolean showOomTips = oomScore >= 1 || verdict == Verdict.OOM_LMKD_LIKELY;

        return new Diagnosis(verdict, confidence, showPhantomFix, useLegacyApi31Adb,
            showBatteryOptFix, showOomTips, peakProcs, effAvail, c.totalMemBytes, telemetry);
    }

    static MemInfo parseMemInfoKb(String raw) {
        long memTotal = -1L, memAvail = -1L, memFree = -1L;
        long buffers = -1L, cached = -1L, swapTotal = -1L, swapFree = -1L;
        if (raw != null && !raw.isEmpty()) {
            String[] lines = raw.split("\n", -1);
            for (String line : lines) {
                int colon = line.indexOf(':');
                if (colon <= 0) continue;
                String key = line.substring(0, colon).trim();
                long val = parseLeadingNonNegLong(line, colon + 1);
                if (val < 0L) continue;
                switch (key) {
                    case "MemTotal": memTotal = val; break;
                    case "MemAvailable": memAvail = val; break;
                    case "MemFree": memFree = val; break;
                    case "Buffers": buffers = val; break;
                    case "Cached": cached = val; break;
                    case "SwapTotal": swapTotal = val; break;
                    case "SwapFree": swapFree = val; break;
                    default: break;
                }
            }
        }
        return new MemInfo(memTotal, memAvail, memFree, buffers, cached, swapTotal, swapFree);
    }

    private static long parseLeadingNonNegLong(String s, int from) {
        int len = s.length();
        int i = from;
        while (i < len && (s.charAt(i) == ' ' || s.charAt(i) == '\t')) i++;
        if (i >= len || s.charAt(i) < '0' || s.charAt(i) > '9') return -1L;
        long v = 0L;
        while (i < len) {
            char ch = s.charAt(i);
            if (ch < '0' || ch > '9') break;
            if (v > (Long.MAX_VALUE - 9L) / 10L) return Long.MAX_VALUE;
            v = v * 10L + (ch - '0');
            i++;
        }
        return v;
    }

    public static NixGcSummary parseNixGcSummary(String raw) {
        if (raw == null || raw.isEmpty()) return new NixGcSummary(false, 0, -1L);
        String clean = stripAnsi(raw);
        Matcher m = NIX_GC_SUMMARY.matcher(clean);
        boolean found = false;
        int deleted = 0;
        long bytes = -1L;
        while (m.find()) {
            try {
                int paths = Integer.parseInt(m.group(1));
                double amount = Double.parseDouble(m.group(2));
                String unit = m.group(3).toLowerCase(Locale.ROOT);
                long mult = unitMultiplier(unit);
                if (mult > 0L) {
                    deleted = paths;
                    bytes = Math.max(0L, Math.round(amount * mult));
                    found = true;
                }
            } catch (NumberFormatException ignored) {}
        }
        return new NixGcSummary(found, deleted, bytes);
    }

    private static long unitMultiplier(String unitLower) {
        switch (unitLower) {
            case "b": return 1L;
            case "kib": return 1024L;
            case "mib": return 1024L * 1024L;
            case "gib": return 1024L * 1024L * 1024L;
            case "tib": return 1024L * 1024L * 1024L * 1024L;
            case "kb": return 1000L;
            case "mb": return 1000L * 1000L;
            case "gb": return 1000L * 1000L * 1000L;
            case "tb": return 1000L * 1000L * 1000L * 1000L;
            default: return -1L;
        }
    }

    static boolean shouldShowBatteryGuide(boolean ignored, boolean dismissed, int instanceCount,
                                          int runningCount, boolean hasStorageGuide,
                                          boolean hasTurnipGuide) {
        if (ignored || dismissed) return false;
        if (instanceCount <= 0 && runningCount <= 0) return false;
        int existingGuides = (hasStorageGuide ? 1 : 0) + (hasTurnipGuide ? 1 : 0);
        if (runningCount <= 0 && existingGuides >= 2) return false;
        return true;
    }

    public static GcMode chooseGcReclaimMode(int remainingNixInstances, boolean sharedNixHasStoreEntries,
                                      boolean nixBusy) {
        if (nixBusy || !sharedNixHasStoreEntries) return GcMode.NONE;
        return remainingNixInstances > 0 ? GcMode.NIX_GC : GcMode.WIPE_EMPTY_STORE;
    }

    /**
     * Resolves Android 12L+ phantom process monitor status matching AOSP
     * {@code FeatureFlagUtils.isEnabled()} override precedence:
     * {@code Settings.Global} &rarr; {@code persist.sys.fflag.override.*} &rarr; default enabled.
     */
    static int resolvePhantomMonitorSetting(int sdkInt, String globalSettingRaw, String persistFflagRaw) {
        if (sdkInt < 32) {
            return PHANTOM_SETTING_UNKNOWN;
        }
        String g = globalSettingRaw != null ? globalSettingRaw.trim() : "";
        if (!g.isEmpty()) {
            return parsePhantomMonitorFlag(g);
        }
        String p = persistFflagRaw != null ? persistFflagRaw.trim() : "";
        if (!p.isEmpty()) {
            return parsePhantomMonitorFlag(p);
        }
        return PHANTOM_SETTING_ENABLED_OR_DEFAULT;
    }

    private static int parsePhantomMonitorFlag(String trimmedNonEmpty) {
        if ("false".equalsIgnoreCase(trimmedNonEmpty) || "0".equals(trimmedNonEmpty)) {
            return PHANTOM_SETTING_DISABLED;
        }
        return PHANTOM_SETTING_ENABLED_OR_DEFAULT;
    }

    static boolean isPhantomCapEnforced(int sdkInt, int phantomSetting) {
        return sdkInt >= 31 && phantomSetting != PHANTOM_SETTING_DISABLED;
    }

    static String adbPhantomFixCommand(int sdkInt) {
        if (sdkInt < 31) return "";
        if (sdkInt == 31) {
            return "adb shell \"/system/bin/device_config set_sync_disabled_for_tests persistent"
                + " && /system/bin/device_config put activity_manager max_phantom_processes 2147483647\"";
        }
        return "adb shell settings put global settings_enable_monitor_phantom_procs false";
    }

    static String formatTelemetryLine(int sdkInt, int peakProcs, long effAvailBytes,
                                      long totalMemBytes, int phantomMonitorSetting,
                                      boolean appInBackground, boolean batteryOptIgnored,
                                      boolean amLowMemory, boolean recentTrimCritical) {
        StringBuilder sb = new StringBuilder(96);
        sb.append("API ").append(sdkInt);
        sb.append(" · procs=").append(peakProcs >= 0 ? Integer.toString(peakProcs) : "?");
        if (effAvailBytes > 0L) {
            long availMib = effAvailBytes / MIB;
            if (totalMemBytes > 0L) {
                long totalMib = totalMemBytes / MIB;
                sb.append(" · mem=").append(availMib).append('/').append(totalMib).append(" MiB");
            } else {
                sb.append(" · mem=").append(availMib).append(" MiB");
            }
        }
        if (sdkInt >= 31) {
            String ph = phantomMonitorSetting == PHANTOM_SETTING_DISABLED ? "off"
                : (phantomMonitorSetting == PHANTOM_SETTING_ENABLED_OR_DEFAULT ? "on" : "?");
            sb.append(" · phantom=").append(ph);
        }
        sb.append(" · bg=").append(appInBackground ? "yes" : "no");
        sb.append(" · battery=").append(batteryOptIgnored ? "unrestricted" : "optimized");
        if (amLowMemory) sb.append(" · lowMem=yes");
        if (recentTrimCritical) sb.append(" · trimCrit=yes");
        return sb.toString();
    }

    static ComputeStatus classifyComputeHealth(int thermalStatus, long availMemBytes,
                                               long totalMemBytes, long lowMemThresholdBytes,
                                               boolean amLowMemory) {
        boolean lowRam = amLowMemory
            || (availMemBytes > 0L && (
                (lowMemThresholdBytes > 0L && availMemBytes <= lowMemThresholdBytes * 2L)
                || availMemBytes < 768L * MIB
                || (totalMemBytes > 0L && availMemBytes * 10L < totalMemBytes)));
        boolean thermalThrottling = thermalStatus >= THERMAL_SEVERE;
        boolean thermalWarm = thermalStatus == THERMAL_MODERATE;
        final ComputeHealth level;
        if (lowRam) level = ComputeHealth.LOW_RAM;
        else if (thermalThrottling) level = ComputeHealth.THROTTLING;
        else if (thermalWarm) level = ComputeHealth.WARM;
        else level = ComputeHealth.OK;
        return new ComputeStatus(level, thermalStatus, availMemBytes, totalMemBytes,
            lowRam, thermalThrottling, thermalWarm);
    }

    static boolean isMainAppProcess(String packageName, String processName) {
        String pkg = packageName != null ? packageName.trim() : "";
        String proc = processName != null ? processName.trim() : "";
        if (proc.isEmpty()) {
            return true;
        }
        String lower = proc.toLowerCase(Locale.ROOT);
        if (lower.contains(":sandboxed_process")
                || lower.contains(":isolated")
                || lower.contains("webview")) {
            return false;
        }
        if (!pkg.isEmpty()) {
            return proc.equals(pkg);
        }
        return proc.indexOf(':') < 0;
    }

    static boolean isMainAppProcess(String packageName, AppExitRecord record) {
        if (record == null) return false;
        if (isIsolatedNotNeededDescription(record.description)) {
            return false;
        }
        return isMainAppProcess(packageName, record.processName);
    }

    private static boolean isIsolatedNotNeededDescription(String description) {
        if (description == null || description.isEmpty()) return false;
        String lower = description.toLowerCase(Locale.ROOT);
        return lower.contains("[isolated not needed]") || lower.contains("isolated not needed");
    }

    static AppExitHint classifyAppExitReason(int reason, int status) {
        return classifyAppExitReason(reason, status, "");
    }

    static AppExitHint classifyAppExitReason(int reason, int status, String description) {
        if (reason == EXIT_REASON_LOW_MEMORY) {
            return AppExitHint.OOM;
        }
        if (reason == EXIT_REASON_FREEZER
                || reason == EXIT_REASON_EXCESSIVE_RESOURCE_USAGE
                || (reason == EXIT_REASON_SIGNALED && (status == 9 || status == 137))) {
            AppExitHint oem = classifyXiaomiOemExit(description);
            return oem != AppExitHint.NONE ? oem : AppExitHint.BATTERY_OR_FREEZER;
        }
        if (reason == EXIT_REASON_USER_REQUESTED) {
            return classifyUserRequestedExit(description);
        }
        if (reason == EXIT_REASON_OTHER) {
            return classifyXiaomiOemExit(description);
        }
        return AppExitHint.NONE;
    }

    private static boolean isBenignExitDescription(String lower) {
        return lower.contains("[isolated not needed]")
            || lower.contains("isolated not needed")
            || lower.contains("clear data")
            || lower.contains("clear_data")
            || lower.contains("cleardata")
            || lower.contains("uninstall")
            || lower.contains("package update")
            || lower.contains("update package")
            || lower.contains("killduetopackageupdate");
    }

    private static AppExitHint classifyUserRequestedExit(String description) {
        if (description == null || description.isEmpty()) {
            return AppExitHint.NONE;
        }
        String lower = description.toLowerCase(Locale.ROOT);
        if (isBenignExitDescription(lower)) {
            return AppExitHint.NONE;
        }
        int iaIdx = lower.indexOf("iawaref[");
        if (iaIdx >= 0) {
            int start = iaIdx + "iawaref[".length();
            int end = lower.indexOf(']', start);
            String tag = (end > start) ? lower.substring(start, end).trim() : "";
            if (tag.isEmpty()) {
                return AppExitHint.NONE;
            }
            if (tag.contains("swipeup") || tag.contains("swipe_up") || tag.contains("onekeyclean")) {
                return AppExitHint.OEM_SWIPE_FORCE_STOP;
            }
            if (tag.contains("update")) {
                return AppExitHint.NONE;
            }
            return AppExitHint.OEM_BG_KILL;
        }
        return classifyXiaomiOemExitLower(lower);
    }

    private static AppExitHint classifyXiaomiOemExit(String description) {
        if (description == null || description.isEmpty()) {
            return AppExitHint.NONE;
        }
        String lower = description.toLowerCase(Locale.ROOT);
        if (isBenignExitDescription(lower)) {
            return AppExitHint.NONE;
        }
        return classifyXiaomiOemExitLower(lower);
    }

    private static AppExitHint classifyXiaomiOemExitLower(String lower) {
        if (lower.contains("swipeupclean")
                || lower.contains("swipe_up_clean")
                || lower.contains("swipe-up-clean")) {
            return AppExitHint.OEM_SWIPE_FORCE_STOP;
        }
        boolean isXiaomiOem = lower.contains("miresmonitor")
            || lower.contains("mi_res_monitor")
            || lower.contains("mi-res-monitor")
            || lower.contains("powerkeeper")
            || containsAsciiWord(lower, "millet");
        if (!isXiaomiOem) {
            return AppExitHint.NONE;
        }
        if (lower.contains("wakelock") || lower.contains("wake_lock") || lower.contains("wake lock")) {
            return AppExitHint.OEM_WAKELOCK_KILL;
        }
        return AppExitHint.OEM_BG_KILL;
    }

    private static boolean containsAsciiWord(String haystack, String needle) {
        int nLen = needle.length();
        int hLen = haystack.length();
        int idx = 0;
        while ((idx = haystack.indexOf(needle, idx)) >= 0) {
            boolean leftOk = idx == 0 || !isAsciiLetter(haystack.charAt(idx - 1));
            int after = idx + nLen;
            boolean rightOk = after >= hLen || !isAsciiLetter(haystack.charAt(after));
            if (leftOk && rightOk) {
                return true;
            }
            idx++;
        }
        return false;
    }

    private static boolean isAsciiLetter(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z');
    }

    static AppExitSelection selectPreviousAppExit(List<AppExitRecord> records, String packageName,
                                                  long lastSeenTs, long nowMs, long maxAgeMs) {
        if (records == null || records.isEmpty()) {
            return new AppExitSelection(0L, null, AppExitHint.NONE);
        }
        long newestMainExitTs = 0L;
        for (AppExitRecord rec : records) {
            if (!isMainAppProcess(packageName, rec)) continue;
            if (rec.timestamp > newestMainExitTs) {
                newestMainExitTs = rec.timestamp;
            }
        }
        if (newestMainExitTs <= 0L) {
            return new AppExitSelection(0L, null, AppExitHint.NONE);
        }
        if (newestMainExitTs <= lastSeenTs) {
            return new AppExitSelection(newestMainExitTs, null, AppExitHint.NONE);
        }
        if (maxAgeMs > 0L && nowMs > 0L && (nowMs - newestMainExitTs) > maxAgeMs) {
            return new AppExitSelection(newestMainExitTs, null, AppExitHint.NONE);
        }
        for (AppExitRecord rec : records) {
            if (!isMainAppProcess(packageName, rec)) continue;
            if (rec.timestamp != newestMainExitTs) continue;
            AppExitHint hint = classifyAppExitReason(rec.reason, rec.status, rec.description);
            if (hint != AppExitHint.NONE) {
                return new AppExitSelection(newestMainExitTs, rec, hint);
            }
        }
        return new AppExitSelection(newestMainExitTs, null, AppExitHint.NONE);
    }

    static Diagnosis buildAppExitDiagnosis(AppExitHint hint, int reason, int status,
                                           int sdkInt, int phantomMonitorSetting,
                                           boolean batteryOptIgnored, long availMemBytes,
                                           long totalMemBytes) {
        AppExitHint effHint = hint != null ? hint : AppExitHint.NONE;
        boolean isOom = effHint == AppExitHint.OOM;
        boolean isOemForceStop = effHint == AppExitHint.OEM_BG_KILL
            || effHint == AppExitHint.OEM_WAKELOCK_KILL
            || effHint == AppExitHint.OEM_SWIPE_FORCE_STOP;

        final Verdict verdict;
        final Confidence confidence;
        switch (effHint) {
            case OOM:
                verdict = Verdict.OOM_LMKD_LIKELY;
                confidence = Confidence.HIGH;
                break;
            case OEM_BG_KILL:
                verdict = Verdict.OEM_BG_KILL;
                confidence = Confidence.HIGH;
                break;
            case OEM_WAKELOCK_KILL:
                verdict = Verdict.OEM_WAKELOCK_KILL;
                confidence = Confidence.HIGH;
                break;
            case OEM_SWIPE_FORCE_STOP:
                verdict = Verdict.OEM_SWIPE_FORCE_STOP;
                confidence = Confidence.HIGH;
                break;
            case BATTERY_OR_FREEZER:
                verdict = Verdict.SIGKILL_UNKNOWN;
                confidence = Confidence.HIGH;
                break;
            default:
                verdict = Verdict.SIGKILL_UNKNOWN;
                confidence = Confidence.LOW;
                break;
        }

        String telemetry = formatTelemetryLine(
            sdkInt, -1, availMemBytes, totalMemBytes,
            phantomMonitorSetting, true, batteryOptIgnored, isOom, false)
            + " · exitReason=" + reason + " status=" + status;

        boolean showPhantomFix = !isOemForceStop && effHint != AppExitHint.NONE
            && sdkInt >= 31 && phantomMonitorSetting != PHANTOM_SETTING_DISABLED;
        boolean useLegacyApi31Adb = showPhantomFix && sdkInt == 31;
        boolean showBatteryOptFix = effHint != AppExitHint.NONE && !batteryOptIgnored;
        boolean showOomTips = isOom;

        return new Diagnosis(verdict, confidence, showPhantomFix, useLegacyApi31Adb,
            showBatteryOptFix, showOomTips, -1, availMemBytes, totalMemBytes, telemetry);
    }
}
