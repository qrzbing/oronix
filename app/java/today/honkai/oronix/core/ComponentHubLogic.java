package today.honkai.oronix.core;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Pure-JVM component registry, 3-tier update policy engine, passive check cooldown policy,
 * Home banner summarization, and skip-version persistence codec (zero {@code android.*}).
 */
public final class ComponentHubLogic {
    private ComponentHubLogic() {}

    public enum ComponentKind {
        HOST_APP,
        COMPANION_APK,
        MANAGED_BUNDLE,
        GPU_DRIVER,
        GUEST_BASE,
        DATA_RULES
    }

    public enum UpdateTier {
        SILENT_DATA,
        NOTIFY_BINARY,
        MANUAL_STORE
    }

    public enum InstallState {
        NOT_INSTALLED,
        INSTALLED_OK,
        UPDATE_AVAILABLE,
        REQUIRES_HOST_UPDATE,
        SIGNATURE_MISMATCH,
        DISABLED,
        INCOMPATIBLE_SPI,
        BREAKER_TRIPPED,
        NEEDS_SETUP
    }

    public enum LocalPackageStatus {
        NOT_INSTALLED,
        OK,
        SIGNATURE_MISMATCH,
        DISABLED,
        UID_INVALID
    }

    public static final long DEFAULT_PASSIVE_COOLDOWN_MS = 12L * 3600L * 1000L;
    public static final int MAX_SKIPPED_ENTRIES = 32;

    private static final int MAX_SKIP_ID_LEN = 64;
    private static final int MAX_SKIP_VER_LEN = 128;

    /* ======================== IMMUTABLE VALUE OBJECTS ======================== */

    public static final class ComponentStatus {
        public final String id;
        public final ComponentKind kind;
        public final UpdateTier tier;
        public final InstallState state;
        public final boolean installed;
        public final String installedVersion;
        public final int installedCode;
        public final String availableVersion;
        public final int availableCode;
        public final String skipVersionKey;
        public final boolean skipped;
        public final boolean actionableUpdate;
        public final String releaseDate;
        public final String releaseSummary;
        public final String downloadUrl;
        public final String releaseUrl;
        public final String sha256;
        public final long sizeBytes;
        public final String detailNote;

        public ComponentStatus(String id,
                               ComponentKind kind,
                               UpdateTier tier,
                               InstallState state,
                               boolean installed,
                               String installedVersion,
                               int installedCode,
                               String availableVersion,
                               int availableCode,
                               String skipVersionKey,
                               boolean skipped,
                               boolean actionableUpdate,
                               String releaseDate,
                               String releaseSummary,
                               String downloadUrl,
                               String releaseUrl,
                               String sha256,
                               long sizeBytes,
                               String detailNote) {
            this.id = nn(id);
            this.kind = kind != null ? kind : ComponentKind.DATA_RULES;
            this.tier = tier != null ? tier : UpdateTier.NOTIFY_BINARY;
            this.state = state != null ? state : InstallState.NOT_INSTALLED;
            this.installed = installed;
            this.installedVersion = nn(installedVersion);
            this.installedCode = Math.max(0, installedCode);
            this.availableVersion = nn(availableVersion);
            this.availableCode = Math.max(0, availableCode);
            this.skipVersionKey = nn(skipVersionKey);
            this.skipped = skipped;
            this.actionableUpdate = actionableUpdate;
            this.releaseDate = nn(releaseDate);
            this.releaseSummary = nn(releaseSummary);
            this.downloadUrl = nn(downloadUrl);
            this.releaseUrl = nn(releaseUrl);
            this.sha256 = nn(sha256);
            this.sizeBytes = Math.max(0L, sizeBytes);
            this.detailNote = nn(detailNote);
        }

        public boolean hasDirectDownload() {
            return !downloadUrl.isEmpty()
                && UpdateManifestLogic.isValidSha256(sha256)
                && sizeBytes > 0L
                && sizeBytes <= UpdateManifestLogic.MAX_APK_BYTES;
        }
    }

    public static final class PassiveCheckDecision {
        public final boolean shouldRun;
        public final String reason;

        public PassiveCheckDecision(boolean shouldRun, String reason) {
            this.shouldRun = shouldRun;
            this.reason = nn(reason);
        }
    }

    public static final class HubSummary {
        public final int actionableUpdateCount;
        public final String bannerFingerprint;
        public final boolean shouldShowHomeBanner;
        public final List<String> actionableIds;

        public HubSummary(int actionableUpdateCount,
                          String bannerFingerprint,
                          boolean shouldShowHomeBanner,
                          List<String> actionableIds) {
            this.actionableUpdateCount = Math.max(0, actionableUpdateCount);
            this.bannerFingerprint = nn(bannerFingerprint);
            this.shouldShowHomeBanner = shouldShowHomeBanner;
            this.actionableIds = actionableIds != null
                ? Collections.unmodifiableList(new ArrayList<>(actionableIds))
                : Collections.emptyList();
        }
    }

    /* ======================== 1. HOST APP EVALUATION ======================== */

    public static ComponentStatus evaluateSelfApp(int hostVersionCode,
                                                  String hostVersionName,
                                                  UpdateManifestLogic.PackageRelease remote,
                                                  Map<String, String> skippedVersions,
                                                  boolean zh) {
        int instCode = Math.max(0, hostVersionCode);
        String instVer = nn(hostVersionName).trim();
        if (remote != null && remote.versionCode > instCode) {
            String skipKey = String.valueOf(remote.versionCode);
            boolean skipped = isVersionSkipped(skippedVersions, UpdateManifestLogic.ID_ORONIX, skipKey);
            boolean direct = remote.isValidDirectDownload();
            return new ComponentStatus(
                UpdateManifestLogic.ID_ORONIX,
                ComponentKind.HOST_APP,
                UpdateTier.NOTIFY_BINARY,
                InstallState.UPDATE_AVAILABLE,
                true,
                instVer,
                instCode,
                remote.versionName,
                remote.versionCode,
                skipKey,
                skipped,
                !skipped,
                remote.date,
                remote.summary(zh),
                direct ? remote.apkUrl : "",
                remote.releaseUrl,
                direct ? remote.sha256 : "",
                direct ? remote.sizeBytes : 0L,
                "");
        }
        return new ComponentStatus(
            UpdateManifestLogic.ID_ORONIX,
            ComponentKind.HOST_APP,
            UpdateTier.NOTIFY_BINARY,
            InstallState.INSTALLED_OK,
            true,
            instVer,
            instCode,
            remote != null ? remote.versionName : "",
            remote != null ? remote.versionCode : 0,
            "",
            false,
            false,
            remote != null ? remote.date : "",
            remote != null ? remote.summary(zh) : "",
            "",
            remote != null ? remote.releaseUrl : "",
            "",
            0L,
            "");
    }

    /* ======================== 2. COMPANION APK EVALUATION ======================== */

    public static ComponentStatus evaluateCompanionApk(String id,
                                                       LocalPackageStatus localStatus,
                                                       int installedCode,
                                                       String installedName,
                                                       int installedProtoOrSpi,
                                                       int installedMinHostSpi,
                                                       int installedMaxHostSpi,
                                                       boolean breakerTripped,
                                                       int hostVersionCode,
                                                       int hostProtoOrSpi,
                                                       int minSupportedHostSpi,
                                                       UpdateManifestLogic.PackageRelease remote,
                                                       Map<String, String> skippedVersions,
                                                       boolean zh) {
        String cid = nn(id).trim();
        LocalPackageStatus loc = localStatus != null ? localStatus : LocalPackageStatus.NOT_INSTALLED;
        boolean installed = loc != LocalPackageStatus.NOT_INSTALLED;
        int instCode = installed ? Math.max(0, installedCode) : 0;
        String instVer = installed ? nn(installedName).trim() : "";

        boolean isDesktop = UpdateManifestLogic.ID_DESKTOP.equals(cid);
        boolean isKeybridge = UpdateManifestLogic.ID_KEYBRIDGE.equals(cid);

        boolean remoteIncompatible = isRemoteCompanionIncompatible(
            isDesktop, isKeybridge, remote, hostVersionCode, hostProtoOrSpi, minSupportedHostSpi);
        boolean localIncompatible = loc == LocalPackageStatus.OK && isLocalCompanionIncompatible(
            isDesktop, isKeybridge, installedProtoOrSpi, installedMinHostSpi, installedMaxHostSpi,
            hostProtoOrSpi, minSupportedHostSpi);

        String availVer = remote != null ? remote.versionName : "";
        int availCode = remote != null ? remote.versionCode : 0;
        String relDate = remote != null ? remote.date : "";
        String relSummary = remote != null ? remote.summary(zh) : "";
        String relUrl = remote != null ? remote.releaseUrl : "";
        boolean canDirect = remote != null && !remoteIncompatible && remote.isValidDirectDownload();
        String dlUrl = canDirect ? remote.apkUrl : "";
        String dlSha = canDirect ? remote.sha256 : "";
        long dlSize = canDirect ? remote.sizeBytes : 0L;

        /* Step 1: Local package anomalies take highest precedence. */
        if (loc == LocalPackageStatus.SIGNATURE_MISMATCH || loc == LocalPackageStatus.UID_INVALID) {
            return new ComponentStatus(
                cid, ComponentKind.COMPANION_APK, UpdateTier.NOTIFY_BINARY,
                InstallState.SIGNATURE_MISMATCH, true, instVer, instCode,
                availVer, availCode, "", false, false,
                relDate, relSummary, dlUrl, relUrl, dlSha, dlSize,
                loc == LocalPackageStatus.UID_INVALID ? "uid_invalid" : "signature_mismatch");
        }
        if (loc == LocalPackageStatus.DISABLED) {
            return new ComponentStatus(
                cid, ComponentKind.COMPANION_APK, UpdateTier.NOTIFY_BINARY,
                InstallState.DISABLED, true, instVer, instCode,
                availVer, availCode, "", false, false,
                relDate, relSummary, dlUrl, relUrl, dlSha, dlSize,
                "disabled");
        }
        if (installed && breakerTripped) {
            return new ComponentStatus(
                cid, ComponentKind.COMPANION_APK, UpdateTier.NOTIFY_BINARY,
                InstallState.BREAKER_TRIPPED, true, instVer, instCode,
                availVer, availCode, "", false, false,
                relDate, relSummary, dlUrl, relUrl, dlSha, dlSize,
                "breaker_tripped");
        }
        if (localIncompatible) {
            return new ComponentStatus(
                cid, ComponentKind.COMPANION_APK, UpdateTier.NOTIFY_BINARY,
                InstallState.INCOMPATIBLE_SPI, true, instVer, instCode,
                availVer, availCode, "", false, false,
                relDate, relSummary, dlUrl, relUrl, dlSha, dlSize,
                "incompatible_spi");
        }

        /* Step 2: Not installed -> zero nag, preserve compatible 1-tap install metadata. */
        if (!installed) {
            String note = "";
            if (remote != null && remoteIncompatible) {
                note = zh ? "需要更新 Oronix 主程序后才能安装" : "Requires a newer Oronix app version";
            }
            return new ComponentStatus(
                cid, ComponentKind.COMPANION_APK, UpdateTier.NOTIFY_BINARY,
                InstallState.NOT_INSTALLED, false, "", 0,
                availVer, availCode, "", false, false,
                relDate, relSummary, dlUrl, relUrl, dlSha, dlSize,
                note);
        }

        /* Step 3: Installed OK -> check remote update & host compatibility gate. */
        if (remote != null && remote.versionCode > instCode) {
            if (remoteIncompatible) {
                String note = zh ? "需要更新 Oronix 主程序后才能升级" : "Requires a newer Oronix app version";
                return new ComponentStatus(
                    cid, ComponentKind.COMPANION_APK, UpdateTier.NOTIFY_BINARY,
                    InstallState.REQUIRES_HOST_UPDATE, true, instVer, instCode,
                    availVer, availCode, "", false, false,
                    relDate, relSummary, "", relUrl, "", 0L,
                    note);
            }
            String skipKey = String.valueOf(remote.versionCode);
            boolean skipped = isVersionSkipped(skippedVersions, cid, skipKey);
            return new ComponentStatus(
                cid, ComponentKind.COMPANION_APK, UpdateTier.NOTIFY_BINARY,
                InstallState.UPDATE_AVAILABLE, true, instVer, instCode,
                availVer, availCode, skipKey, skipped, !skipped,
                relDate, relSummary, dlUrl, relUrl, dlSha, dlSize,
                "");
        }

        return new ComponentStatus(
            cid, ComponentKind.COMPANION_APK, UpdateTier.NOTIFY_BINARY,
            InstallState.INSTALLED_OK, true, instVer, instCode,
            availVer, availCode, "", false, false,
            relDate, relSummary, "", relUrl, "", 0L,
            "");
    }

    private static boolean isRemoteCompanionIncompatible(boolean isDesktop,
                                                         boolean isKeybridge,
                                                         UpdateManifestLogic.PackageRelease remote,
                                                         int hostVersionCode,
                                                         int hostProtoOrSpi,
                                                         int minSupportedHostSpi) {
        if (remote == null) return false;
        if (remote.minHostVersionCode > 0 && remote.minHostVersionCode > hostVersionCode) {
            return true;
        }
        if (isDesktop) {
            if (remote.spiVersion > 0 && (
                    remote.spiVersion < minSupportedHostSpi
                    || remote.spiVersion > hostProtoOrSpi
                    || (remote.minHostSpiVersion > 0 && hostProtoOrSpi < remote.minHostSpiVersion)
                    || (remote.maxHostSpiVersion > 0 && hostProtoOrSpi > remote.maxHostSpiVersion))) {
                return true;
            }
            if ((remote.minHostSpiVersion > 0 && hostProtoOrSpi < remote.minHostSpiVersion)
                    || (remote.maxHostSpiVersion > 0 && hostProtoOrSpi > remote.maxHostSpiVersion)) {
                return true;
            }
            return false;
        }
        if (isKeybridge) {
            return remote.protocolVersion > 0 && remote.protocolVersion != hostProtoOrSpi;
        }
        return remote.protocolVersion > 0 && hostProtoOrSpi > 0 && remote.protocolVersion != hostProtoOrSpi;
    }

    private static boolean isLocalCompanionIncompatible(boolean isDesktop,
                                                        boolean isKeybridge,
                                                        int installedProtoOrSpi,
                                                        int installedMinHostSpi,
                                                        int installedMaxHostSpi,
                                                        int hostProtoOrSpi,
                                                        int minSupportedHostSpi) {
        if (isDesktop) {
            if (installedProtoOrSpi > 0
                    && (installedProtoOrSpi < minSupportedHostSpi || installedProtoOrSpi > hostProtoOrSpi)) {
                return true;
            }
            if (installedMinHostSpi > 0 && hostProtoOrSpi < installedMinHostSpi) return true;
            if (installedMaxHostSpi > 0 && hostProtoOrSpi > installedMaxHostSpi) return true;
            return false;
        }
        if (isKeybridge) {
            return installedProtoOrSpi > 0 && hostProtoOrSpi > 0 && installedProtoOrSpi != hostProtoOrSpi;
        }
        return installedProtoOrSpi > 0 && hostProtoOrSpi > 0 && installedProtoOrSpi != hostProtoOrSpi;
    }

    /* ======================== 3. AQUICAST WEB BUNDLE EVALUATION ======================== */

    public static ComponentStatus evaluateAquicastBundle(boolean installed,
                                                         String installedVersion,
                                                         String installedSha256,
                                                         String remoteVersion,
                                                         String remoteSha256,
                                                         String releaseDate,
                                                         String releaseSummary,
                                                         Map<String, String> skippedVersions) {
        String instVer = nn(installedVersion).trim();
        String remVer = nn(remoteVersion).trim();
        String normInstSha = UpdateManifestLogic.normalizeSha256(installedSha256);
        String normRemSha = UpdateManifestLogic.normalizeSha256(remoteSha256);
        String cmpInstSha = !normInstSha.isEmpty() ? normInstSha : nn(installedSha256).trim().toLowerCase(Locale.ROOT);
        String cmpRemSha = !normRemSha.isEmpty() ? normRemSha : nn(remoteSha256).trim().toLowerCase(Locale.ROOT);

        if (!installed) {
            return new ComponentStatus(
                UpdateManifestLogic.ID_AQUICAST,
                ComponentKind.MANAGED_BUNDLE,
                UpdateTier.NOTIFY_BINARY,
                InstallState.NOT_INSTALLED,
                false, "", 0,
                remVer, 0,
                "", false, false,
                nn(releaseDate).trim(), nn(releaseSummary).trim(),
                "", "", normRemSha, 0L, "");
        }

        boolean hasRemote = !remVer.isEmpty() || !cmpRemSha.isEmpty();
        boolean differs;
        if (!hasRemote) {
            differs = false;
        } else if (!cmpRemSha.isEmpty() && !cmpInstSha.isEmpty()) {
            differs = !cmpRemSha.equals(cmpInstSha);
        } else if (!remVer.isEmpty() && !instVer.isEmpty()) {
            differs = !remVer.equals(instVer);
        } else {
            differs = !cmpRemSha.isEmpty() ? !cmpRemSha.equals(cmpInstSha) : !remVer.equals(instVer);
        }

        if (differs) {
            String skipKey = !cmpRemSha.isEmpty() ? cmpRemSha : remVer;
            boolean skipped = isVersionSkipped(skippedVersions, UpdateManifestLogic.ID_AQUICAST, skipKey);
            return new ComponentStatus(
                UpdateManifestLogic.ID_AQUICAST,
                ComponentKind.MANAGED_BUNDLE,
                UpdateTier.NOTIFY_BINARY,
                InstallState.UPDATE_AVAILABLE,
                true, instVer, 0,
                remVer, 0,
                skipKey, skipped, !skipped,
                nn(releaseDate).trim(), nn(releaseSummary).trim(),
                "", "", normRemSha, 0L, "");
        }

        return new ComponentStatus(
            UpdateManifestLogic.ID_AQUICAST,
            ComponentKind.MANAGED_BUNDLE,
            UpdateTier.NOTIFY_BINARY,
            InstallState.INSTALLED_OK,
            true, instVer, 0,
            remVer, 0,
            "", false, false,
            nn(releaseDate).trim(), nn(releaseSummary).trim(),
            "", "", normRemSha, 0L, "");
    }

    /* ======================== 4. MANAGED BASE EVALUATION ======================== */

    public static ComponentStatus evaluateManagedBase(int nixInstanceCount,
                                                      List<String> installedBaseRevs,
                                                      UpdateManifestLogic.BaseRelease remoteBase,
                                                      Map<String, String> skippedVersions,
                                                      boolean zh) {
        int totalNix = Math.max(0, nixInstanceCount);
        String remoteRev = (remoteBase != null && UpdateManifestLogic.isValidCommitRev(remoteBase.rev))
            ? remoteBase.rev : "";
        String availVer = !remoteRev.isEmpty() ? shortRev(remoteRev) : "";
        String relDate = remoteBase != null ? remoteBase.date : "";
        String relSummary = remoteBase != null ? remoteBase.summary(zh) : "";

        if (totalNix == 0) {
            return new ComponentStatus(
                UpdateManifestLogic.ID_MANAGED_BASE,
                ComponentKind.GUEST_BASE,
                UpdateTier.NOTIFY_BINARY,
                InstallState.NOT_INSTALLED,
                false, "", 0,
                availVer, 0,
                "", false, false,
                relDate, relSummary,
                "", "", "", 0L, "");
        }

        int knownCount = 0;
        int outdatedCount = 0;
        int unknownCount = 0;
        Set<String> distinctKnown = new LinkedHashSet<>();
        int provided = installedBaseRevs != null ? installedBaseRevs.size() : 0;
        if (installedBaseRevs != null) {
            for (String rev : installedBaseRevs) {
                if (UpdateManifestLogic.isValidCommitRev(rev)) {
                    knownCount++;
                    distinctKnown.add(rev);
                    if (!remoteRev.isEmpty() && !remoteRev.equals(rev)) {
                        outdatedCount++;
                    }
                } else {
                    unknownCount++;
                }
            }
        }
        if (provided < totalNix) {
            unknownCount += (totalNix - provided);
        }

        String instVer = "";
        if (!distinctKnown.isEmpty()) {
            String first = shortRev(distinctKnown.iterator().next());
            instVer = distinctKnown.size() == 1 ? first : (first + "...");
        }

        if (!remoteRev.isEmpty() && outdatedCount > 0) {
            boolean skipped = isVersionSkipped(skippedVersions, UpdateManifestLogic.ID_MANAGED_BASE, remoteRev);
            String note = "outdated=" + outdatedCount + "/" + totalNix
                + (unknownCount > 0 ? ",unknown=" + unknownCount : "");
            return new ComponentStatus(
                UpdateManifestLogic.ID_MANAGED_BASE,
                ComponentKind.GUEST_BASE,
                UpdateTier.NOTIFY_BINARY,
                InstallState.UPDATE_AVAILABLE,
                true, instVer, 0,
                availVer, 0,
                remoteRev, skipped, !skipped,
                relDate, relSummary,
                "", "", "", 0L, note);
        }

        String note = (knownCount == 0 && unknownCount > 0) ? ("unknown=" + unknownCount) : "";
        return new ComponentStatus(
            UpdateManifestLogic.ID_MANAGED_BASE,
            ComponentKind.GUEST_BASE,
            UpdateTier.NOTIFY_BINARY,
            InstallState.INSTALLED_OK,
            true, instVer, 0,
            availVer, 0,
            "", false, false,
            relDate, relSummary,
            "", "", "", 0L, note);
    }

    /* ======================== 5. GPU DRIVER SUMMARY EVALUATION ======================== */

    public static ComponentStatus evaluateGpuDriverSummary(boolean hostNeedsUpdate,
                                                           String hostInstalledTag,
                                                           String hostAvailableTag,
                                                           int guestOutdatedCount,
                                                           String guestAvailableTag,
                                                           boolean hasSetupGap,
                                                           Map<String, String> skippedVersions) {
        String hInst = nn(hostInstalledTag).trim();
        String hAvail = nn(hostAvailableTag).trim();
        String gAvail = nn(guestAvailableTag).trim();
        int gOutdated = Math.max(0, guestOutdatedCount);
        boolean guestNeedsUpdate = gOutdated > 0;
        boolean anyUpdate = hostNeedsUpdate || guestNeedsUpdate;

        if (anyUpdate) {
            StringBuilder skipSb = new StringBuilder();
            StringBuilder noteSb = new StringBuilder();
            if (hostNeedsUpdate) {
                skipSb.append("host:").append(!hAvail.isEmpty() ? hAvail : "update");
                noteSb.append("host");
            }
            if (guestNeedsUpdate) {
                if (skipSb.length() > 0) skipSb.append('|');
                skipSb.append("guest:").append(!gAvail.isEmpty() ? gAvail : "update");
                if (noteSb.length() > 0) noteSb.append(',');
                noteSb.append("guest_outdated=").append(gOutdated);
            }
            String skipKey = skipSb.toString();
            String availVer;
            if (!hAvail.isEmpty() && !gAvail.isEmpty() && !hAvail.equals(gAvail)) {
                availVer = hAvail + " / " + gAvail;
            } else if (!hAvail.isEmpty()) {
                availVer = hAvail;
            } else {
                availVer = gAvail;
            }
            boolean skipped = isVersionSkipped(skippedVersions, UpdateManifestLogic.ID_GPU_DRIVER, skipKey);
            return new ComponentStatus(
                UpdateManifestLogic.ID_GPU_DRIVER,
                ComponentKind.GPU_DRIVER,
                UpdateTier.NOTIFY_BINARY,
                InstallState.UPDATE_AVAILABLE,
                true, hInst, 0,
                availVer, 0,
                skipKey, skipped, !skipped,
                "", "", "", "", "", 0L, noteSb.toString());
        }

        if (hasSetupGap) {
            String availVer = !hAvail.isEmpty() ? hAvail : gAvail;
            return new ComponentStatus(
                UpdateManifestLogic.ID_GPU_DRIVER,
                ComponentKind.GPU_DRIVER,
                UpdateTier.NOTIFY_BINARY,
                InstallState.NEEDS_SETUP,
                !hInst.isEmpty(), hInst, 0,
                availVer, 0,
                "", false, false,
                "", "", "", "", "", 0L, "needs_setup");
        }

        return new ComponentStatus(
            UpdateManifestLogic.ID_GPU_DRIVER,
            ComponentKind.GPU_DRIVER,
            UpdateTier.NOTIFY_BINARY,
            InstallState.INSTALLED_OK,
            !hInst.isEmpty(), hInst, 0,
            !hAvail.isEmpty() ? hAvail : gAvail, 0,
            "", false, false,
            "", "", "", "", "", 0L, "");
    }

    /* ======================== 6. APP COMPAT RULES (TIER 1 SILENT) ======================== */

    public static ComponentStatus evaluateAppCompatRules(long lastUpdatedAtMs, boolean usingCachedCopy) {
        long ts = Math.max(0L, lastUpdatedAtMs);
        return new ComponentStatus(
            UpdateManifestLogic.ID_APP_COMPAT,
            ComponentKind.DATA_RULES,
            UpdateTier.SILENT_DATA,
            InstallState.INSTALLED_OK,
            true,
            usingCachedCopy ? "cached" : "bundled",
            0,
            "",
            0,
            "",
            false,
            false,
            "",
            "",
            "",
            "",
            "",
            0L,
            ts > 0L ? String.valueOf(ts) : "");
    }

    /* ======================== 7. PASSIVE CHECK ELIGIBILITY ======================== */

    public static PassiveCheckDecision evaluatePassiveCheckEligibility(boolean autoCheckEnabled,
                                                                       boolean wifiOnly,
                                                                       boolean isConnected,
                                                                       boolean isUnmeteredOrWifi,
                                                                       long lastCheckMs,
                                                                       long nowMs,
                                                                       long cooldownMs) {
        if (!autoCheckEnabled) {
            return new PassiveCheckDecision(false, "disabled");
        }
        if (!isConnected) {
            return new PassiveCheckDecision(false, "offline");
        }
        if (wifiOnly && !isUnmeteredOrWifi) {
            return new PassiveCheckDecision(false, "metered_network");
        }
        if (lastCheckMs <= 0L) {
            return new PassiveCheckDecision(true, "never_checked");
        }
        if (nowMs < lastCheckMs) {
            return new PassiveCheckDecision(true, "clock_skew_refresh");
        }
        long effCooldown = Math.max(0L, cooldownMs);
        if ((nowMs - lastCheckMs) < effCooldown) {
            return new PassiveCheckDecision(false, "cooldown");
        }
        return new PassiveCheckDecision(true, "cooldown_elapsed");
    }

    /* ======================== 8. HUB SUMMARY & HOME BANNER FINGERPRINT ======================== */

    public static HubSummary summarize(List<ComponentStatus> components, String dismissedHomeFingerprint) {
        List<ComponentStatus> actionable = new ArrayList<>();
        if (components != null) {
            for (ComponentStatus c : components) {
                if (isCountedAsActionable(c)) {
                    actionable.add(c);
                }
            }
        }
        actionable.sort(new Comparator<ComponentStatus>() {
            @Override
            public int compare(ComponentStatus a, ComponentStatus b) {
                int cmp = a.id.compareTo(b.id);
                if (cmp != 0) return cmp;
                return a.skipVersionKey.compareTo(b.skipVersionKey);
            }
        });

        List<String> ids = new ArrayList<>(actionable.size());
        StringBuilder fp = new StringBuilder();
        for (ComponentStatus c : actionable) {
            ids.add(c.id);
            if (fp.length() > 0) fp.append(';');
            fp.append(c.id).append(':').append(c.skipVersionKey);
        }
        String fingerprint = fp.toString();
        int count = actionable.size();
        boolean show = count > 0 && !fingerprint.equals(nn(dismissedHomeFingerprint));
        return new HubSummary(count, fingerprint, show, ids);
    }

    private static boolean isCountedAsActionable(ComponentStatus c) {
        return c != null
            && c.actionableUpdate
            && c.installed
            && !c.skipped
            && c.tier != UpdateTier.SILENT_DATA
            && c.state == InstallState.UPDATE_AVAILABLE;
    }

    /* ======================== 9. SKIPPED-VERSION MAP CODEC ======================== */

    /**
     * Pure-JVM newline/pipe-safe, control-char-stripped, bounded ({@link #MAX_SKIPPED_ENTRIES})
     * persistence codec for user-skipped component versions.
     * Wire format: {@code <id>=<verKey>} lines separated by {@code '\n'} (preserves {@code '|'} inside values).
     */
    public static final class SkipVersionMap {
        private SkipVersionMap() {}

        public static Map<String, String> parseSkippedVersions(String raw) {
            return ComponentHubLogic.parseSkippedVersions(raw);
        }

        public static String serializeSkippedVersions(Map<String, String> map) {
            return ComponentHubLogic.serializeSkippedVersions(map);
        }

        public static Map<String, String> withSkipped(Map<String, String> map, String id, String verKey) {
            return ComponentHubLogic.withSkipped(map, id, verKey);
        }

        public static Map<String, String> withoutSkipped(Map<String, String> map, String id) {
            return ComponentHubLogic.withoutSkipped(map, id);
        }
    }

    public static Map<String, String> parseSkippedVersions(String raw) {
        if (raw == null || raw.isEmpty()) return Collections.emptyMap();
        Map<String, String> out = new LinkedHashMap<>();
        String[] lines = raw.split("\\r?\\n");
        for (String line : lines) {
            if (line == null || line.isEmpty()) continue;
            int eq = line.indexOf('=');
            if (eq <= 0 || eq >= line.length() - 1) continue;
            String cleanId = sanitizeSkipId(line.substring(0, eq));
            String cleanVer = sanitizeSkipVer(line.substring(eq + 1));
            if (cleanId.isEmpty() || cleanVer.isEmpty()) continue;
            if (!out.containsKey(cleanId) && out.size() >= MAX_SKIPPED_ENTRIES) continue;
            out.put(cleanId, cleanVer);
        }
        return Collections.unmodifiableMap(out);
    }

    public static String serializeSkippedVersions(Map<String, String> map) {
        if (map == null || map.isEmpty()) return "";
        Map<String, String> cleaned = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : map.entrySet()) {
            if (e.getKey() == null || e.getValue() == null) continue;
            String cleanId = sanitizeSkipId(e.getKey());
            String cleanVer = sanitizeSkipVer(e.getValue());
            if (cleanId.isEmpty() || cleanVer.isEmpty()) continue;
            if (!cleaned.containsKey(cleanId) && cleaned.size() >= MAX_SKIPPED_ENTRIES) break;
            cleaned.put(cleanId, cleanVer);
        }
        if (cleaned.isEmpty()) return "";
        List<String> keys = new ArrayList<>(cleaned.keySet());
        Collections.sort(keys);
        StringBuilder sb = new StringBuilder(keys.size() * 24);
        for (int i = 0; i < keys.size(); i++) {
            if (i > 0) sb.append('\n');
            String k = keys.get(i);
            sb.append(k).append('=').append(cleaned.get(k));
        }
        return sb.toString();
    }

    public static Map<String, String> withSkipped(Map<String, String> map, String id, String verKey) {
        LinkedHashMap<String, String> out = new LinkedHashMap<>();
        if (map != null) {
            for (Map.Entry<String, String> e : map.entrySet()) {
                if (e.getKey() == null || e.getValue() == null) continue;
                String k = sanitizeSkipId(e.getKey());
                String v = sanitizeSkipVer(e.getValue());
                if (!k.isEmpty() && !v.isEmpty()) {
                    out.put(k, v);
                }
            }
        }
        String cleanId = sanitizeSkipId(id);
        String cleanVer = sanitizeSkipVer(verKey);
        if (!cleanId.isEmpty() && !cleanVer.isEmpty()) {
            out.remove(cleanId);
            out.put(cleanId, cleanVer);
        }
        while (out.size() > MAX_SKIPPED_ENTRIES) {
            String oldest = out.keySet().iterator().next();
            out.remove(oldest);
        }
        return Collections.unmodifiableMap(out);
    }

    public static Map<String, String> withoutSkipped(Map<String, String> map, String id) {
        if (map == null || map.isEmpty()) return Collections.emptyMap();
        String target = sanitizeSkipId(id);
        LinkedHashMap<String, String> out = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : map.entrySet()) {
            if (e.getKey() == null || e.getValue() == null) continue;
            String k = sanitizeSkipId(e.getKey());
            String v = sanitizeSkipVer(e.getValue());
            if (!k.isEmpty() && !v.isEmpty() && !k.equals(target) && out.size() < MAX_SKIPPED_ENTRIES) {
                out.put(k, v);
            }
        }
        return Collections.unmodifiableMap(out);
    }

    private static boolean isVersionSkipped(Map<String, String> skippedVersions, String id, String skipVersionKey) {
        if (skippedVersions == null || skippedVersions.isEmpty()) return false;
        String cleanId = sanitizeSkipId(id);
        String cleanKey = sanitizeSkipVer(skipVersionKey);
        if (cleanId.isEmpty() || cleanKey.isEmpty()) return false;
        String stored = skippedVersions.get(cleanId);
        return stored != null && cleanKey.equals(sanitizeSkipVer(stored));
    }

    private static String sanitizeSkipId(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        if (s.isEmpty()) return "";
        StringBuilder sb = new StringBuilder(Math.min(s.length(), MAX_SKIP_ID_LEN));
        for (int i = 0; i < s.length() && sb.length() < MAX_SKIP_ID_LEN; i++) {
            char c = s.charAt(i);
            boolean ok = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z')
                || (c >= '0' && c <= '9') || c == '_' || c == '-' || c == '.';
            if (ok) sb.append(c);
        }
        return sb.toString();
    }

    private static String sanitizeSkipVer(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        if (s.isEmpty()) return "";
        StringBuilder sb = new StringBuilder(Math.min(s.length(), MAX_SKIP_VER_LEN));
        for (int i = 0; i < s.length() && sb.length() < MAX_SKIP_VER_LEN; i++) {
            char c = s.charAt(i);
            if (c >= 0x20 && c != 0x7f) sb.append(c);
        }
        return sb.toString().trim();
    }

    private static String shortRev(String rev) {
        if (rev == null) return "";
        return rev.length() > 7 ? rev.substring(0, 7) : rev;
    }

    private static String nn(String s) {
        return s != null ? s : "";
    }
}
