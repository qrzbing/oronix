package today.honkai.oronix.platform;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.ApplicationExitInfo;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import android.system.StructUtsname;
import android.widget.TextView;
import android.widget.Toast;
import java.io.File;
import java.io.FileDescriptor;
import java.io.OutputStream;
import java.net.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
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
import today.honkai.oronix.core.GuestConfigLogic;
import today.honkai.oronix.core.HttpClient;
import today.honkai.oronix.core.MirrorLogic;
import today.honkai.oronix.core.PosixFs;
import today.honkai.oronix.core.PrefsStore;
import today.honkai.oronix.core.SystemSettingsIntents;
import today.honkai.oronix.distro.Instance;
import today.honkai.oronix.distro.InstanceProvisioner;
import today.honkai.oronix.distro.InstanceStore;
import today.honkai.oronix.distro.SharedNixStore;
import today.honkai.oronix.gpu.GpuCatalogLogic;
import today.honkai.oronix.gpu.GpuDeviceProbe;
import today.honkai.oronix.gpu.GuestGpuStore;
import today.honkai.oronix.gpu.TurnipLogic;
import today.honkai.oronix.gpu.TurnipRepo;
import today.honkai.oronix.gpu.TurnipStore;
import today.honkai.oronix.portal.PortalBridge;
import today.honkai.oronix.ui.AsyncActionRunner;
import today.honkai.oronix.ui.UiKit;
import today.honkai.oronix.usb.UsbBridgeClient;
import today.honkai.oronix.usb.UsbBridgeLogic;
import today.honkai.oronix.usb.UsbServer;
import today.honkai.oronix.usb.UsbStorageLogic;
import today.honkai.oronix.usb.UsbStorageManager;

/**
 * Off-UI-thread Android diagnostics snapshot collector, clipboard copier, and SAF {@code .txt} exporter.
 * Delegates all redaction and formatting to pure-JVM {@link DiagnosticsLogic}.
 */
public final class DiagnosticsCollector {
    private static final int MAX_EVENT_LOG_LINES = 80;
    private static final int MAX_APP_LOG_LINES = 80;
    private static final int MAX_LOGCAT_LINES = 120;
    private static final int MAX_APP_EXITS = 5;
    private static final String[] GPU_DEVICE_NODES = {
        "/dev/kgsl-3d0",
        "/dev/mali0",
        "/dev/dma_heap/system",
        "/dev/dma_heap/system-uncached",
        "/dev/dri/renderD128"
    };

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

    /**
     * Collects a redacted diagnostics snapshot off the UI thread, safely truncates it to ≤ 64 KiB,
     * POSTs it via HTTPS to {@code url}, and displays the returned {@code OX-XXXX} report code.
     */
    public static void uploadReportAsync(Activity act, String url) {
        if (act == null || act.isFinishing() || act.isDestroyed()) return;
        String endpoint = DiagnosticsLogic.resolveDiagEndpointUrl(url);
        if (endpoint.isEmpty()) {
            Toast.makeText(act, I18n.t(S.rel_diag_upload_url_invalid), Toast.LENGTH_LONG).show();
            return;
        }
        UiKit.Palette p = new UiKit.Palette(UiKit.isDark(act));
        Context app = act.getApplicationContext();
        AsyncActionRunner.runWithProgress(act, p, I18n.t(S.rel_diag_upload_confirm_title),
            I18n.t(S.rel_diag_upload_progress), true, I18n.t(S.rel_diag_upload_confirm_title),
            (cancel, progress) -> {
                progress.onStage(I18n.t(S.rel_diag_upload_progress), 25);
                DiagnosticsLogic.Snapshot snap = collect(app);
                String report = DiagnosticsLogic.buildReport(snap);
                byte[] payload = DiagnosticsLogic.truncateForUpload(report, DiagnosticsLogic.MAX_UPLOAD_BYTES)
                    .getBytes(StandardCharsets.UTF_8);
                if (cancel != null) cancel.check();
                progress.onStage(I18n.t(S.rel_diag_upload_progress), 70);
                boolean debugBuild = (app.getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0;
                Map<String, String> headers = new LinkedHashMap<>();
                headers.put("X-Oronix-Version", snap.appVersion);
                headers.put("X-Oronix-Build", debugBuild ? "debug" : "release");
                Proxy proxy = HttpClient.parseProxy(PrefsStore.getProxy(app));
                HttpClient.PostResult post = HttpClient.postPlainText(
                    app, endpoint, proxy, payload, DiagnosticsLogic.DIAG_USER_AGENT, headers, 16384, cancel);
                progress.onStage(I18n.t(S.turnip_stage_done), 100);
                return DiagnosticsLogic.parseDiagUploadResponse(post.code, post.body);
            },
            res -> showUploadResultDialog(act, p, res),
            null,
            err -> {
                String msg = (err != null && err.getMessage() != null && !err.getMessage().isEmpty())
                    ? err.getMessage() : "unknown";
                UiKit.styledConfirmDialog(act, p, I18n.t(S.rel_diag_upload_confirm_title),
                    I18n.t(S.rel_diag_upload_failed, msg), I18n.t(S.common_ok), false, null);
            });
    }

    private static void showUploadResultDialog(Activity act, UiKit.Palette p, DiagnosticsLogic.UploadResult res) {
        if (res != null && res.ok && !res.code.isEmpty()) {
            TextView tv = UiKit.text(act, I18n.t(S.rel_diag_upload_done_msg, res.code), 14f, p.textSecondary, UiKit.SANS);
            tv.setTextIsSelectable(true);
            tv.setLineSpacing(UiKit.dp(act, 3), 1f);
            tv.setPadding(UiKit.dp(act, 2), 0, UiKit.dp(act, 2), 0);
            UiKit.StyledDialog sd = UiKit.styledDialog(act, p, I18n.t(S.rel_diag_upload_done_title), tv);
            sd.addSecondaryAction(p, I18n.t(S.common_close), sd::dismiss);
            sd.addPrimaryAction(p, I18n.t(S.rel_diag_upload_copy_code), () -> {
                ClipboardManager cm = (ClipboardManager) act.getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm != null) {
                    cm.setPrimaryClip(ClipData.newPlainText("Oronix Diag Code", res.code));
                    Toast.makeText(act, I18n.t(S.rel_diag_upload_code_copied, res.code), Toast.LENGTH_SHORT).show();
                }
                sd.dismiss();
            });
            sd.show();
            return;
        }
        String errCode = res != null ? res.error : "";
        String msg;
        if ("rate_limited".equals(errCode)) {
            msg = I18n.t(S.rel_diag_upload_err_rate_limited);
        } else if ("too_large".equals(errCode)) {
            msg = I18n.t(S.rel_diag_upload_err_too_large);
        } else if ("invalid_report".equals(errCode)) {
            msg = I18n.t(S.rel_diag_upload_err_invalid);
        } else if ("disabled".equals(errCode)) {
            msg = I18n.t(S.rel_diag_upload_err_disabled);
        } else {
            String detail = !errCode.isEmpty() ? errCode
                : (res != null && res.httpCode > 0 ? ("HTTP " + res.httpCode) : "unknown");
            msg = I18n.t(S.rel_diag_upload_failed, detail);
        }
        UiKit.styledConfirmDialog(act, p, I18n.t(S.rel_diag_upload_confirm_title),
            msg, I18n.t(S.common_ok), false, null);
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
        MirrorLogic.RuntimeAbiStatus runtimeAbi = InstanceProvisioner.runtimeAbiStatus(app);
        String supported64 = Build.SUPPORTED_64_BIT_ABIS != null && Build.SUPPORTED_64_BIT_ABIS.length > 0
            ? String.join(", ", Build.SUPPORTED_64_BIT_ABIS) : "none";
        String januxAbiLabel = !runtimeAbi.packagedJanuxAbi.isEmpty()
            ? runtimeAbi.packagedJanuxAbi : "missing/invalid";
        b.manufacturer(Build.MANUFACTURER)
            .brand(Build.BRAND)
            .model(Build.MODEL)
            .socModel(soc)
            .abi(runtimeAbi.effectiveAbi)
            .supported64BitAbis(supported64)
            .packagedJanuxAbi(januxAbiLabel)
            .abiWarning(runtimeAbi.diagnosticWarning())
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

        /* GPU, Catalog v2, Host/Guest v2 stores, System Vulkan & read-only device-node probes */
        String gpuRenderer = "";
        try { gpuRenderer = GpuDeviceProbe.probeGpuRenderer(); } catch (Throwable ignored) {}
        GpuCatalogLogic.CatalogV2 catalogV2 = null;
        boolean catalogV2Verified = false;
        try {
            catalogV2 = TurnipRepo.readCachedCatalogV2(app);
            catalogV2Verified = TurnipRepo.hasVerifiedCachedCatalogV2(app);
        } catch (Throwable ignored) {}
        String catalogV2Status = DiagnosticsLogic.formatCatalogV2Status(
            catalogV2Verified,
            catalogV2 != null ? catalogV2.catalogSeq : 0L,
            catalogV2 != null ? catalogV2.generatedAt : "");

        GpuCatalogLogic.DeviceMatchResult gpuMatch = null;
        String recSummary = "";
        try {
            gpuMatch = GpuCatalogLogic.matchDevice(catalogV2, GpuDeviceProbe.probeV2Input(gpuRenderer));
            if (gpuMatch.supported) {
                recSummary = gpuMatch.channelId;
                if (!gpuMatch.quirkIds.isEmpty()) {
                    recSummary += " quirks=" + String.join(",", gpuMatch.quirkIds);
                }
            } else if (gpuMatch.isExplicitlyUnsupported()) {
                recSummary = "unsupported:" + gpuMatch.ruleId;
            }
        } catch (Throwable ignored) {}

        String hostGpuMode = PrefsStore.getHostGpuMode(app);
        TurnipStore.InstalledHostInfo hostMeta = null;
        try { hostMeta = TurnipStore.readHostMeta(app); } catch (Throwable ignored) {}
        String hostV2Meta = hostMeta != null
            ? DiagnosticsLogic.formatHostDriverV2Meta(
                hostMeta.family, hostMeta.channel, hostMeta.version,
                hostMeta.minApi, hostMeta.needsLibHardware, hostMeta.sha256, hostMeta.source)
            : "not installed";

        boolean preferSysVk = TurnipStore.shouldPreferSysVkBeforeCustomHost(app, hostGpuMode);
        TurnipStore.InstalledHostInfo activeHost = preferSysVk ? null : TurnipStore.readActiveHostDriver(app);
        String activeHostFam = (activeHost != null && !activeHost.isCustomLocal()) ? activeHost.family : "";
        String activeHostCh = (activeHost != null && !activeHost.isCustomLocal()) ? activeHost.channel : "";

        String topVariantWarn = "";
        try {
            GpuCatalogLogic.ChannelMismatch hostMismatch = GpuCatalogLogic.evaluateChannelMismatch(
                catalogV2, gpuMatch, activeHostFam, activeHostCh, "", "");
            if (hostMismatch.hasMismatch()) {
                topVariantWarn = GpuCatalogLogic.formatChannelMismatchDiagnostic(hostMismatch);
            }
        } catch (Throwable ignored) {}

        GuestGpuStore.InstalledPack currentGuestPack = null;
        List<GuestGpuStore.InstalledPack> installedPacks = Collections.emptyList();
        try {
            currentGuestPack = GuestGpuStore.readCurrentPack(app);
            installedPacks = GuestGpuStore.listInstalledPacks(app);
        } catch (Throwable ignored) {}
        String guestStoreStatus = currentGuestPack != null
            ? DiagnosticsLogic.formatGuestGpuStoreSummary(
                currentGuestPack.packId, currentGuestPack.family, currentGuestPack.channel,
                currentGuestPack.version, currentGuestPack.sha256, installedPacks.size())
            : DiagnosticsLogic.formatGuestGpuStoreSummary("", "", "", "", "", installedPacks.size());

        Set<String> globalQuirkKeys = new LinkedHashSet<>();
        if (gpuMatch != null && !gpuMatch.effectiveGuestEnv.isEmpty()) {
            globalQuirkKeys.addAll(gpuMatch.effectiveGuestEnv.keySet());
        }
        if (currentGuestPack != null && !currentGuestPack.guestEnv.isEmpty()) {
            globalQuirkKeys.addAll(currentGuestPack.guestEnv.keySet());
        }

        TurnipLogic.GpuState globalGpu = TurnipStore.classifyGlobalGpu(app, instances);
        String globalFam = TurnipStore.detectGlobalDriverFamily(app, instances);
        String globalGuestLabel;
        if (currentGuestPack != null) {
            globalGuestLabel = currentGuestPack.displayName(catalogV2);
        } else {
            TurnipLogic.InstalledGuestInfo legacyGlobal = TurnipStore.readGlobalDefaultGuestDriver(app);
            globalGuestLabel = legacyGlobal != null ? legacyGlobal.displayName(null) : "none";
        }
        String sysVkProbe = TurnipStore.probeSystemVulkanGuarded(app);
        b.gpuRenderer(gpuRenderer)
            .recommendedTurnipVariant(recSummary)
            .gpuCatalogV2Status(catalogV2Status)
            .hostDriverV2Meta(hostV2Meta)
            .guestGpuStoreStatus(guestStoreStatus)
            .activeGpuQuirkEnvKeys(new ArrayList<>(globalQuirkKeys))
            .globalGpuStateLabel(globalGpu.name() + " (" + TurnipLogic.gpuBadgeLabel(globalGpu, globalFam) + ")"
                + "\nGlobal Guest GPU: " + globalGuestLabel)
            .hostGpuMode(hostGpuMode)
            .waylandGpuStatusDetail(WaylandServer.gpuStatusLabel(app))
            .hostTurnipVersion(TurnipStore.hostTurnipSummaryWithMeta(app))
            .hostTurnipBreakerError(TurnipStore.hostTurnipBlockedError(app))
            .hostSysVkBreakerError(TurnipStore.hostSysVkBlockedError(app))
            .systemVulkanProbe(sysVkProbe)
            .deviceNodeProbes(probeGpuDeviceNodes())
            .globalZinkEnabled(PrefsStore.isZinkEnabled(app))
            .customVkIcdSet(!PrefsStore.getVkIcd(app).isEmpty())
            .experimentalVgbmEnabled(PrefsStore.isExperimentalVgbmEnabled(app))
            .hostDmaheapImport(WaylandServer.hasDmaheapImport())
            .hostNeedsGuestPresentSync(WaylandServer.needsGuestPresentSync());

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
            .githubTokenConfigured(PrefsStore.hasGithubToken(app))
            .extraCachesEnabled(PrefsStore.hasEnabledExtraCache(app));

        /* Runtime & sanitized instances (NO raw usernames, names, or custom paths!) */
        List<DiagnosticsLogic.InstanceSummary> instSummaries = new ArrayList<>(instances.size());
        for (Instance inst : instances) {
            if (inst == null) continue;
            TurnipLogic.GpuState igpu = TurnipStore.classifyInstanceGpu(app, inst);
            String gpuMode = inst.effectiveGuestGpuMode(app);
            GuestGpuStore.InstalledPack instPack = GuestGpuStore.resolveInstancePack(app, inst);
            String packIdForDiag = "";
            if (instPack != null) {
                packIdForDiag = instPack.packId;
            } else if (GuestConfigLogic.GUEST_GPU_MODE_PINNED.equals(gpuMode)
                    && inst.guestGpuPackId != null
                    && GpuCatalogLogic.isValidPackId(inst.guestGpuPackId.trim())) {
                packIdForDiag = inst.guestGpuPackId.trim() + " (missing)";
            }

            boolean wsiApplicable = instPack != null;
            List<String> missingWsiLibs = Collections.emptyList();
            if (wsiApplicable) {
                GuestGpuStore.WsiLibCheckResult wsi = GuestGpuStore.checkInstanceWsiLibs(app, inst);
                if (!wsi.ready) missingWsiLibs = wsi.missingLibs;
            }

            Set<String> instQuirkKeys = new LinkedHashSet<>();
            if (instPack != null) {
                if (!instPack.guestEnv.isEmpty()) instQuirkKeys.addAll(instPack.guestEnv.keySet());
                if (gpuMatch != null && gpuMatch.supported
                        && instPack.family.equals(gpuMatch.familyId)
                        && !gpuMatch.effectiveGuestEnv.isEmpty()) {
                    instQuirkKeys.addAll(gpuMatch.effectiveGuestEnv.keySet());
                }
            }

            String guestLabel;
            if (instPack != null) {
                guestLabel = instPack.displayName(catalogV2);
            } else {
                TurnipLogic.InstalledGuestInfo guestInfo = TurnipStore.readInstalledGuestTurnip(app, inst);
                guestLabel = guestInfo != null ? guestInfo.displayName(null) : "none";
            }

            String instVariantWarn = "";
            try {
                String guestFam = (instPack != null && !instPack.isCustomLocal()) ? instPack.family : "";
                String guestCh = (instPack != null && !instPack.isCustomLocal()) ? instPack.channel : "";
                GpuCatalogLogic.ChannelMismatch instMismatch = GpuCatalogLogic.evaluateChannelMismatch(
                    catalogV2, gpuMatch, activeHostFam, activeHostCh, guestFam, guestCh);
                if (instMismatch.hasMismatch()) {
                    instVariantWarn = GpuCatalogLogic.formatChannelMismatchDiagnostic(instMismatch);
                    if (topVariantWarn.isEmpty()) topVariantWarn = instVariantWarn;
                }
            } catch (Throwable ignored) {}
            long sz = cachedSizes.containsKey(inst.id) ? cachedSizes.get(inst.id) : -1L;
            String mirrorMode = (inst.mirrorId == null || inst.mirrorId.isEmpty())
                ? "global" : DiagnosticsLogic.sanitizeMirrorId(inst.mirrorId);
            boolean instRunning = LinuxService.isRunning(inst.id);
            DiagnosticsLogic.RuntimeProbe rtProbe = instRunning
                ? SessionManager.probeInstanceRuntime(inst.id) : null;
            instSummaries.add(new DiagnosticsLogic.InstanceSummary(
                inst.distroLabel(),
                "janux",
                inst.fakeRoot,
                inst.effectiveZink(app),
                instRunning,
                igpu.name(),
                guestLabel,
                inst.cachedAppCount,
                sz,
                inst.effectiveBinds(app).length,
                inst.sharedSsh,
                inst.proxy != null && !inst.proxy.trim().isEmpty(),
                mirrorMode,
                instVariantWarn,
                rtProbe,
                gpuMode,
                packIdForDiag,
                wsiApplicable,
                missingWsiLibs,
                new ArrayList<>(instQuirkKeys)));
        }
        if (!topVariantWarn.isEmpty()) {
            b.gpuVariantWarning(topVariantWarn);
        }

        int sharedTerms = LinuxService.listSharedTerminals(null).size();
        int dedicatedTerms = TerminalActivity.listDedicatedTerminals(null).size();
        File bootstrapTar = InstanceProvisioner.cachedBootstrapTar(app);
        String bootstrapLabel = bootstrapTar.isFile()
            ? ("cached (" + DiagnosticsLogic.formatBytes(bootstrapTar.length())
                + (PosixFs.isValidGzipFile(bootstrapTar) ? ", valid gzip)" : ", invalid)"))
            : "not cached";
        boolean wlRunning = WaylandServer.isRunning();
        int wlSocketState = wlRunning
            ? (SessionManager.isWaylandSocketPresent(app)
                ? DiagnosticsLogic.PROBE_OK : DiagnosticsLogic.PROBE_MISSING)
            : DiagnosticsLogic.PROBE_UNPROBED;
        b.waylandRunning(wlRunning)
            .waylandSocketState(wlSocketState)
            .pulseRunning(PulseServer.isRunning())
            .micPrefEnabled(PrefsStore.isMicEnabled(app))
            .recordAudioGranted(SystemSettingsIntents.hasRecordAudioPermission(app))
            .micPreset(PrefsStore.getMicPreset(app))
            .micFgsDeferred(LinuxService.isMicFgsDeferred())
            .activeRecordStreams(PulseServer.hasActiveRecordStreams())
            .gamepadRunning(GamepadServer.isRunning())
            .connectedGamepadCount(GamepadServer.connectedDeviceCount())
            .usbBridgeSummary(formatUsbBridgeSummary(app))
            .usbSdlHidLibusb(PrefsStore.isUsbSdlHidLibusbEnabled(app))
            .usbStorageSummary(formatUsbStorageSummary(app))
            .activePortalCount(PortalBridge.activeInstanceCount())
            .runningInstanceCount(LinuxService.runningCount())
            .openWindowCount(WaylandServer.windowCount())
            .runningAppCount(LinuxService.listRunningApps(null).size())
            .runningTerminalCount(sharedTerms)
            .runningDedicatedTerminalCount(dedicatedTerms)
            .sharedNixSizeBytes(SharedNixStore.getCachedSharedNixSize())
            .bootstrapCacheLabel(bootstrapLabel)
            .instances(instSummaries);

        /* Recent bounded logs */
        b.eventLogs(AppLogStore.recentLines("", AppLogStore.CAT_EVENT, MAX_EVENT_LOG_LINES))
            .appLogs(AppLogStore.recentLines("", AppLogStore.CAT_APP, MAX_APP_LOG_LINES))
            .nativeLogcat(AppLogStore.recentLogcatLines(MAX_LOGCAT_LINES))
            .waylandNativeLogs(WaylandServer.recentNativeLogs(MAX_LOGCAT_LINES));

        return b.build();
    }

    private static String formatUsbBridgeSummary(Context app) {
        try {
            UsbBridgeClient.StatusSnapshot snap = UsbBridgeClient.getInstance().getStatusSnapshot(app);
            StringBuilder sb = new StringBuilder(96);
            sb.append(snap.enabledInOronix ? "on" : "off");
            sb.append(" · state=").append(snap.state.name().toLowerCase(Locale.ROOT));
            if (snap.installed) {
                sb.append(" · sig=").append(snap.signatureValid ? "ok" : "mismatch");
                if (snap.packageDisabled) sb.append(" (disabled)");
            }
            if (snap.bound) {
                sb.append(" · proto=v").append(snap.protocolVersion);
                sb.append(" · policy=").append(UsbBridgeLogic.policyToPref(snap.policy));
                sb.append(" · devices=").append(snap.devices.size());
            }
            if (UsbServer.isRunning()) {
                sb.append(" · server=running");
            }
            sb.append(" · SDL HID libusb=")
                .append(PrefsStore.isUsbSdlHidLibusbEnabled(app) ? "on" : "off");
            return sb.toString();
        } catch (Throwable ignored) {
            return "unknown";
        }
    }

    private static String formatUsbStorageSummary(Context app) {
        try {
            boolean usbOn = PrefsStore.isUsbBridgeEnabled(app);
            boolean storOn = PrefsStore.isUsbStorageMountEnabled(app);
            boolean hasPerm = UsbStorageManager.hasStoragePermission(app);
            int count = UsbStorageLogic.shouldBindUsbStorage(usbOn, storOn, hasPerm)
                ? UsbStorageManager.queryMountedVolumes(app).size()
                : 0;
            return UsbStorageLogic.formatDiagnosticsStatus(usbOn, storOn, hasPerm, count);
        } catch (Throwable ignored) {
            return "unknown";
        }
    }

    private static List<String> probeGpuDeviceNodes() {
        List<String> out = new ArrayList<>(GPU_DEVICE_NODES.length);
        for (String path : GPU_DEVICE_NODES) {
            out.add(probeSingleDeviceNode(path));
        }
        return out;
    }

    private static String probeSingleDeviceNode(String path) {
        boolean exists = false;
        String statInfo = "";
        try {
            StructStat st = Os.lstat(path);
            exists = true;
            statInfo = "mode=0" + Integer.toOctalString(st.st_mode & 07777);
        } catch (ErrnoException e) {
            if (e.errno == OsConstants.ENOENT) {
                return path + ": missing (ENOENT)";
            }
            statInfo = "lstat=" + formatErrno(e.errno);
        } catch (Throwable ignored) {}
        try {
            FileDescriptor fd = Os.open(path,
                OsConstants.O_RDONLY | OsConstants.O_CLOEXEC | OsConstants.O_NONBLOCK, 0);
            try { Os.close(fd); } catch (Throwable ignored) {}
            return path + ": " + (exists ? (statInfo + " ") : "") + "open(O_RDONLY)=ok";
        } catch (ErrnoException e) {
            return path + ": " + (exists ? (statInfo + " ") : "") + "open(O_RDONLY)=" + formatErrno(e.errno);
        } catch (Throwable ignored) {
            return path + ": open(O_RDONLY)=err";
        }
    }

    private static String formatErrno(int errno) {
        String name = OsConstants.errnoName(errno);
        return (name != null && !name.isEmpty()) ? (name + "(" + errno + ")") : ("errno=" + errno);
    }

    private static List<DiagnosticsLogic.ExitSummary> collectRecentAppExits(Context app) {
        if (Build.VERSION.SDK_INT < 30) return Collections.emptyList();
        try {
            ActivityManager am = (ActivityManager) app.getSystemService(Context.ACTIVITY_SERVICE);
            if (am == null) return Collections.emptyList();
            List<ApplicationExitInfo> list = am.getHistoricalProcessExitReasons(app.getPackageName(), 0, MAX_APP_EXITS);
            if (list == null || list.isEmpty()) return Collections.emptyList();
            String pkg = app.getPackageName();
            List<DiagnosticsLogic.ExitSummary> out = new ArrayList<>(list.size());
            for (ApplicationExitInfo info : list) {
                if (info == null) continue;
                String rawDesc = info.getDescription() != null ? info.getDescription().trim() : "";
                String desc = rawDesc.length() > 160 ? (rawDesc.substring(0, 160) + "...") : rawDesc;
                ReliabilityLogic.AppExitRecord rec = new ReliabilityLogic.AppExitRecord(
                    info.getProcessName(), info.getTimestamp(), info.getReason(), info.getStatus(), rawDesc);
                String procTag = ReliabilityLogic.isMainAppProcess(pkg, rec) ? "" : "isolated";
                out.add(new DiagnosticsLogic.ExitSummary(
                    info.getTimestamp() > 0L ? formatUtcIso(info.getTimestamp()) : "",
                    info.getReason(),
                    info.getStatus(),
                    desc,
                    procTag));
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
