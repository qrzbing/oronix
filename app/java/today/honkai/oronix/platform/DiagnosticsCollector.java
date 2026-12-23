package today.honkai.oronix.platform;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.ApplicationExitInfo;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.system.Os;
import android.system.StructUtsname;
import android.widget.Toast;
import java.io.File;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;
import org.json.JSONArray;
import org.json.JSONObject;
import today.honkai.oronix.GamepadServer;
import today.honkai.oronix.I18n;
import today.honkai.oronix.LinuxService;
import today.honkai.oronix.PulseServer;
import today.honkai.oronix.S;
import today.honkai.oronix.WaylandServer;
import today.honkai.oronix.core.AppLogStore;
import today.honkai.oronix.core.PrefsStore;
import today.honkai.oronix.core.SystemSettingsIntents;
import today.honkai.oronix.distro.Instance;
import today.honkai.oronix.distro.InstanceProvisioner;
import today.honkai.oronix.distro.InstanceStore;
import today.honkai.oronix.distro.SharedNixStore;
import today.honkai.oronix.gpu.GpuDeviceProbe;
import today.honkai.oronix.gpu.TurnipLogic;
import today.honkai.oronix.gpu.TurnipStore;
import today.honkai.oronix.portal.PortalBridge;
import today.honkai.oronix.ui.AsyncActionRunner;

/**
 * Off-UI-thread Android diagnostics snapshot collector, clipboard copier, and SAF {@code .txt} exporter.
 * Delegates all redaction and formatting to pure-JVM {@link DiagnosticsLogic}.
 */
public final class DiagnosticsCollector {
    private static final int MAX_EVENT_LOG_LINES = 80;
    private static final int MAX_APP_LOG_LINES = 80;
    private static final int MAX_LOGCAT_LINES = 120;
    private static final int MAX_APP_EXITS = 5;

    private DiagnosticsCollector() {}

    /** Builds the default filename {@code oronix-diagnostics-YYYYMMDD-HHmmss.txt}. */
    public static String defaultExportFilename() {
        SimpleDateFormat fmt = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US);
        return DiagnosticsLogic.exportFileName(fmt.format(new Date()));
    }

    /** Collects a live snapshot off the UI thread and copies the redacted report to Android clipboard. */
    public static void copyToClipboardAsync(Activity act) {
        if (act == null || act.isFinishing() || act.isDestroyed()) return;
        Context app = act.getApplicationContext();
        AsyncActionRunner.runAsync(act,
            () -> buildRedactedReport(app),
            report -> {
                ClipboardManager cm = (ClipboardManager) act.getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm != null) {
                    cm.setPrimaryClip(ClipData.newPlainText("Oronix Diagnostics", report));
                    Toast.makeText(act, I18n.t(S.rel_diag_copied_toast), Toast.LENGTH_SHORT).show();
                }
            },
            err -> Toast.makeText(act,
                I18n.t(S.rel_diag_export_failed, err != null && err.getMessage() != null ? err.getMessage() : "unknown"),
                Toast.LENGTH_SHORT).show());
    }

    /** Collects a live redacted diagnostics report off the UI thread and writes it to {@code uri}. */
    public static void writeReportToUriAsync(Activity act, Uri uri, Runnable onDone) {
        if (act == null || uri == null || act.isFinishing() || act.isDestroyed()) {
            if (onDone != null) onDone.run();
            return;
        }
        Context app = act.getApplicationContext();
        AsyncActionRunner.runAsync(act,
            () -> {
                String report = buildRedactedReport(app);
                try (OutputStream os = app.getContentResolver().openOutputStream(uri)) {
                    if (os == null) throw new java.io.IOException("Failed to open output stream");
                    os.write(report.getBytes(StandardCharsets.UTF_8));
                    os.flush();
                }
                return Boolean.TRUE;
            },
            ok -> {
                Toast.makeText(act, I18n.t(S.rel_diag_exported_toast), Toast.LENGTH_SHORT).show();
                if (onDone != null) onDone.run();
            },
            err -> {
                Toast.makeText(act,
                    I18n.t(S.rel_diag_export_failed, err != null && err.getMessage() != null ? err.getMessage() : "unknown"),
                    Toast.LENGTH_SHORT).show();
                if (onDone != null) onDone.run();
            });
    }

    /** Blocking: must be called off the UI thread. */
    public static String buildRedactedReport(Context ctx) {
        return DiagnosticsLogic.buildReport(collect(ctx));
    }

    /** Blocking: must be called off the UI thread. */
    public static DiagnosticsLogic.Snapshot collect(Context ctx) {
        Context app = ctx.getApplicationContext();
        DiagnosticsLogic.Snapshot.Builder b = DiagnosticsLogic.Snapshot.builder()
            .generatedAtUtc(formatUtcIso(System.currentTimeMillis()));

        /* App version & locale */
        String verName = "unknown";
        int verCode = 0;
        try {
            PackageManager pm = app.getPackageManager();
            PackageInfo pi = Build.VERSION.SDK_INT >= 33
                ? pm.getPackageInfo(app.getPackageName(), PackageManager.PackageInfoFlags.of(0))
                : getPackageInfoLegacy(pm, app.getPackageName());
            if (pi != null) {
                if (pi.versionName != null && !pi.versionName.isEmpty()) verName = pi.versionName;
                verCode = (int) pi.getLongVersionCode();
            }
        } catch (Throwable ignored) {}
        String cfgLang = PrefsStore.getAppLang(app);
        b.appVersion(verName)
            .appVersionCode(verCode)
            .appLang(cfgLang.isEmpty() ? ("system (" + I18n.effectiveTag() + ")") : cfgLang);

        /* Device, SoC, OS, Kernel */
        String soc = Build.VERSION.SDK_INT >= 31 && Build.SOC_MODEL != null ? Build.SOC_MODEL.trim() : "";
        String kRel = "", kMach = "";
        try {
            StructUtsname uts = Os.uname();
            if (uts != null) {
                kRel = uts.release != null ? uts.release : "";
                kMach = uts.machine != null ? uts.machine : "";
            }
        } catch (Throwable ignored) {}
        b.manufacturer(Build.MANUFACTURER)
            .brand(Build.BRAND)
            .model(Build.MODEL)
            .socModel(soc)
            .abi(InstanceProvisioner.deviceAbi())
            .sdkInt(Build.VERSION.SDK_INT)
            .androidRelease(Build.VERSION.RELEASE)
            .kernelRelease(kRel)
            .kernelMachine(kMach);

        /* Memory & compute health */
        ReliabilityLogic.ComputeStatus health = ReliabilityMonitor.sampleComputeHealth(app);
        if (health != null) {
            b.availMemBytes(health.availMemBytes)
                .totalMemBytes(health.totalMemBytes)
                .computeHealthLevel(health.level.name())
                .thermalStatus(health.thermalStatus);
        }

        /* Instances (loaded once and reused for GPU + instance summary) */
        List<Instance> instances = InstanceStore.list(app);
        Map<String, Long> cachedSizes = readInstanceCachedSizes(app);

        /* GPU & Turnip */
        String gpuRenderer = "";
        try { gpuRenderer = GpuDeviceProbe.probeGpuRenderer(); } catch (Throwable ignored) {}
        String recVariant = "";
        try { recVariant = GpuDeviceProbe.recommendForCurrentDevice(app, gpuRenderer); } catch (Throwable ignored) {}
        TurnipLogic.GpuState globalGpu = TurnipStore.classifyGlobalGpu(app, instances);
        b.gpuRenderer(gpuRenderer)
            .recommendedTurnipVariant(recVariant)
            .globalGpuStateLabel(globalGpu.name() + " (" + TurnipLogic.gpuBadgeLabel(globalGpu) + ")")
            .waylandGpuStatusDetail(WaylandServer.gpuStatusLabel(app))
            .hostTurnipVersion(TurnipStore.hostTurnipSummaryWithMeta(app))
            .hostTurnipBreakerError(TurnipStore.hostTurnipBlockedError(app))
            .globalZinkEnabled(PrefsStore.isZinkEnabled(app))
            .customVkIcdSet(!PrefsStore.getVkIcd(app).isEmpty());

        /* Security & Compatibility */
        b.compatGlycinDisabled(PrefsStore.isCompatGlycin(app))
            .compatSandboxDisabled(PrefsStore.isCompatSandbox(app))
            .allowDataControl(PrefsStore.isAllowDataControl(app));

        /* Reliability & Process Guardrails */
        int liveProcs = ReliabilityMonitor.currentChildProcessCount();
        int peakProcs = Math.max(liveProcs, ReliabilityMonitor.recentPeakChildProcs());
        ReliabilityMonitor.Incident inc = ReliabilityMonitor.latestIncident();
        String incSummary = "";
        if (inc != null && inc.diagnosis != null) {
            incSummary = inc.diagnosis.verdict + " (" + inc.diagnosis.confidence + ") source=" + inc.sourceLabel
                + " rc=" + inc.exitCode + " · " + inc.diagnosis.telemetrySummary;
        }
        b.phantomMonitorSetting(ReliabilityMonitor.readPhantomMonitorSetting(app))
            .liveChildProcs(liveProcs)
            .peakChildProcs(peakProcs)
            .batteryOptIgnored(SystemSettingsIntents.isIgnoringBatteryOptimizations(app))
            .keepCpuAwake(PrefsStore.isKeepCpuAwakeEnabled(app))
            .wakeLockHeld(LinuxService.isCpuWakeLockHeld())
            .allFilesAccessGranted(SystemSettingsIntents.hasAllFilesAccess(app))
            .latestIncidentSummary(incSummary)
            .recentAppExits(collectRecentAppExits(app));

        /* Network & Mirrors (NO raw proxy URL or credentials!) */
        b.mirrorPresetId(PrefsStore.getMirror(app))
            .syncMirrorsEnabled(PrefsStore.isSyncMirrorsEnabled(app))
            .customProxyEnabled(!PrefsStore.getProxy(app).isEmpty())
            .githubMirrorMode(PrefsStore.getGithubMirrorMode(app))
            .extraCachesEnabled(PrefsStore.hasEnabledExtraCache(app));

        /* Runtime & sanitized instances (NO raw usernames, names, or custom paths!) */
        List<DiagnosticsLogic.InstanceSummary> instSummaries = new ArrayList<>(instances.size());
        for (Instance inst : instances) {
            if (inst == null) continue;
            TurnipLogic.GpuState igpu = TurnipStore.classifyInstanceGpu(app, inst);
            TurnipLogic.InstalledGuestInfo guestInfo = TurnipStore.readInstalledGuestTurnip(app, inst);
            String guestLabel = guestInfo != null ? guestInfo.displayName(null) : "none";
            long sz = cachedSizes.containsKey(inst.id) ? cachedSizes.get(inst.id) : -1L;
            String mirrorMode = (inst.mirrorId == null || inst.mirrorId.isEmpty())
                ? "global" : DiagnosticsLogic.sanitizeMirrorId(inst.mirrorId);
            instSummaries.add(new DiagnosticsLogic.InstanceSummary(
                inst.distroLabel(),
                "janux",
                inst.fakeRoot,
                inst.effectiveZink(app),
                LinuxService.isRunning(inst.id),
                igpu.name(),
                guestLabel,
                inst.cachedAppCount,
                sz,
                inst.effectiveBinds(app).length,
                inst.sharedSsh,
                inst.proxy != null && !inst.proxy.trim().isEmpty(),
                mirrorMode));
        }

        b.waylandRunning(WaylandServer.isRunning())
            .pulseRunning(PulseServer.isRunning())
            .gamepadRunning(GamepadServer.isRunning())
            .connectedGamepadCount(GamepadServer.connectedDeviceCount())
            .activePortalCount(PortalBridge.activeInstanceCount())
            .runningInstanceCount(LinuxService.runningCount())
            .openWindowCount(WaylandServer.windowCount())
            .runningAppCount(LinuxService.listRunningApps(null).size())
            .runningTerminalCount(LinuxService.listSharedTerminals(null).size())
            .sharedNixSizeBytes(SharedNixStore.getCachedSharedNixSize())
            .instances(instSummaries);

        /* Recent bounded logs */
        b.eventLogs(AppLogStore.recentLines("", AppLogStore.CAT_EVENT, MAX_EVENT_LOG_LINES))
            .appLogs(AppLogStore.recentLines("", AppLogStore.CAT_APP, MAX_APP_LOG_LINES))
            .nativeLogcat(AppLogStore.recentLogcatLines(MAX_LOGCAT_LINES));

        return b.build();
    }

    private static List<DiagnosticsLogic.ExitSummary> collectRecentAppExits(Context app) {
        if (Build.VERSION.SDK_INT < 30) return Collections.emptyList();
        try {
            ActivityManager am = (ActivityManager) app.getSystemService(Context.ACTIVITY_SERVICE);
            if (am == null) return Collections.emptyList();
            List<ApplicationExitInfo> list = am.getHistoricalProcessExitReasons(app.getPackageName(), 0, MAX_APP_EXITS);
            if (list == null || list.isEmpty()) return Collections.emptyList();
            List<DiagnosticsLogic.ExitSummary> out = new ArrayList<>(list.size());
            for (ApplicationExitInfo info : list) {
                if (info == null) continue;
                String desc = info.getDescription() != null ? info.getDescription().trim() : "";
                if (desc.length() > 160) desc = desc.substring(0, 160) + "...";
                out.add(new DiagnosticsLogic.ExitSummary(
                    info.getTimestamp() > 0L ? formatUtcIso(info.getTimestamp()) : "",
                    info.getReason(),
                    info.getStatus(),
                    desc));
            }
            return out;
        } catch (Throwable ignored) {
            return Collections.emptyList();
        }
    }

    private static Map<String, Long> readInstanceCachedSizes(Context app) {
        Map<String, Long> out = new HashMap<>();
        try {
            File f = new File(app.getFilesDir(), "instances.json");
            if (!f.isFile()) return out;
            String raw = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
            JSONArray arr = new JSONArray(raw);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                String id = o.optString("id", "");
                if (!id.isEmpty() && o.has("cachedSizeBytes")) {
                    out.put(id, o.optLong("cachedSizeBytes", -1L));
                }
            }
        } catch (Throwable ignored) {}
        return out;
    }

    private static String formatUtcIso(long epochMs) {
        SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US);
        fmt.setTimeZone(TimeZone.getTimeZone("UTC"));
        return fmt.format(new Date(epochMs));
    }

    @SuppressWarnings("deprecation")
    private static PackageInfo getPackageInfoLegacy(PackageManager pm, String pkg)
            throws PackageManager.NameNotFoundException {
        return pm.getPackageInfo(pkg, 0);
    }
}
