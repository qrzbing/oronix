package today.honkai.oronix.core;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Pure-JVM table-driven unit tests for ComponentHubLogic (3-tier policy, companion gates, cooldown, banner, skip codec). */
public final class ComponentHubLogicTest {
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    private static final String SHA_1 = "ea351ea7b15f25b289879c8d8ae07518ce51b7769a09a7892c75516dd553dcff";
    private static final String SHA_2 = "0f11f161a70c1d6bb7749253da519d470d07384dff0ad40448b94c3368bba228";
    private static final String REV_OLD = "1111111111111111111111111111111111111111";
    private static final String REV_NEW = "2222222222222222222222222222222222222222";
    private static final String APK_ORONIX = "https://github.com/qrzbing/oronix/releases/download/v0.6.0/oronix.apk";
    private static final String REL_ORONIX = "https://github.com/qrzbing/oronix/releases/tag/v0.6.0";
    private static final String APK_KB = "https://github.com/qrzbing/oronix/releases/download/kb-1.2/keybridge.apk";
    private static final String REL_KB = "https://github.com/qrzbing/oronix/releases/tag/kb-1.2";
    private static final String APK_DT = "https://github.com/qrzbing/oronix-desktop/releases/download/v0.5/desktop.apk";
    private static final String REL_DT = "https://github.com/qrzbing/oronix-desktop/releases/tag/v0.5";

    public static void main(String[] args) {
        testEvaluateSelfApp();
        testEvaluateCompanionApkMatrix();
        testEvaluateAquicastBundle();
        testEvaluateManagedBase();
        testEvaluateGpuDriverSummary();
        testEvaluateAppCompatRules();
        testPassiveCheckEligibilityMatrix();
        testSummarizeAndHomeBannerFingerprint();
        testSkipVersionMapCodecAndBounds();

        System.out.println("ComponentHubLogicTest: " + passed + " checks passed");
    }

    private static UpdateManifestLogic.PackageRelease makePkg(String id, String pkg, int code, String name,
                                                              String sha, long size, String apk, String rel,
                                                              int minHost, int proto, int spi, int minSpi, int maxSpi) {
        return new UpdateManifestLogic.PackageRelease(
            id, pkg, code, name, sha, size, apk, rel,
            minHost, proto, spi, minSpi, maxSpi,
            "2026-12-25", "Summary EN", "中文说明");
    }

    private static void testEvaluateSelfApp() {
        UpdateManifestLogic.PackageRelease newerDirect = makePkg(
            UpdateManifestLogic.ID_ORONIX, UpdateManifestLogic.HOST_PACKAGE, 600, "0.6.0",
            SHA_1, 12_000_000L, APK_ORONIX, REL_ORONIX, 0, 0, 0, 0, 0);
        UpdateManifestLogic.PackageRelease newerReleaseOnly = makePkg(
            UpdateManifestLogic.ID_ORONIX, UpdateManifestLogic.HOST_PACKAGE, 600, "0.6.0",
            "", 0L, "", REL_ORONIX, 0, 0, 0, 0, 0);
        UpdateManifestLogic.PackageRelease sameVer = makePkg(
            UpdateManifestLogic.ID_ORONIX, UpdateManifestLogic.HOST_PACKAGE, 550, "0.5.5",
            SHA_1, 12_000_000L, APK_ORONIX, REL_ORONIX, 0, 0, 0, 0, 0);
        UpdateManifestLogic.PackageRelease olderVer = makePkg(
            UpdateManifestLogic.ID_ORONIX, UpdateManifestLogic.HOST_PACKAGE, 500, "0.5.0",
            SHA_1, 12_000_000L, APK_ORONIX, REL_ORONIX, 0, 0, 0, 0, 0);

        Map<String, String> emptySkip = Collections.emptyMap();
        Map<String, String> skip600 = ComponentHubLogic.withSkipped(emptySkip, UpdateManifestLogic.ID_ORONIX, "600");

        ComponentHubLogic.ComponentStatus upToDate = ComponentHubLogic.evaluateSelfApp(550, "0.5.5", sameVer, emptySkip, false);
        check(upToDate.state == ComponentHubLogic.InstallState.INSTALLED_OK && !upToDate.actionableUpdate
            && upToDate.installed && upToDate.kind == ComponentHubLogic.ComponentKind.HOST_APP
            && upToDate.tier == ComponentHubLogic.UpdateTier.NOTIFY_BINARY, "self up-to-date");

        ComponentHubLogic.ComponentStatus older = ComponentHubLogic.evaluateSelfApp(550, "0.5.5", olderVer, emptySkip, false);
        check(older.state == ComponentHubLogic.InstallState.INSTALLED_OK && !older.actionableUpdate, "self older remote");

        ComponentHubLogic.ComponentStatus noRemote = ComponentHubLogic.evaluateSelfApp(550, "0.5.5", null, emptySkip, false);
        check(noRemote.state == ComponentHubLogic.InstallState.INSTALLED_OK && !noRemote.actionableUpdate
            && "0.5.5".equals(noRemote.installedVersion), "self null remote");

        ComponentHubLogic.ComponentStatus avail = ComponentHubLogic.evaluateSelfApp(550, "0.5.5", newerDirect, emptySkip, true);
        check(avail.state == ComponentHubLogic.InstallState.UPDATE_AVAILABLE && avail.actionableUpdate && !avail.skipped
            && "600".equals(avail.skipVersionKey) && avail.availableCode == 600 && "0.6.0".equals(avail.availableVersion)
            && avail.hasDirectDownload() && APK_ORONIX.equals(avail.downloadUrl) && REL_ORONIX.equals(avail.releaseUrl)
            && "中文说明".equals(avail.releaseSummary), "self newer actionable with direct download");

        ComponentHubLogic.ComponentStatus relOnly = ComponentHubLogic.evaluateSelfApp(550, "0.5.5", newerReleaseOnly, emptySkip, false);
        check(relOnly.state == ComponentHubLogic.InstallState.UPDATE_AVAILABLE && relOnly.actionableUpdate
            && !relOnly.hasDirectDownload() && relOnly.downloadUrl.isEmpty() && REL_ORONIX.equals(relOnly.releaseUrl)
            && "Summary EN".equals(relOnly.releaseSummary), "self newer releaseUrl-only");

        ComponentHubLogic.ComponentStatus skipped = ComponentHubLogic.evaluateSelfApp(550, "0.5.5", newerDirect, skip600, false);
        check(skipped.state == ComponentHubLogic.InstallState.UPDATE_AVAILABLE && skipped.skipped
            && !skipped.actionableUpdate && "600".equals(skipped.skipVersionKey) && skipped.hasDirectDownload(),
            "self skipped keeps UPDATE_AVAILABLE + direct download while suppressing actionableUpdate");
    }

    private static void testEvaluateCompanionApkMatrix() {
        Map<String, String> empty = Collections.emptyMap();

        /* ---------- KEYBRIDGE ---------- */
        UpdateManifestLogic.PackageRelease kbCompatNew = makePkg(
            UpdateManifestLogic.ID_KEYBRIDGE, UpdateManifestLogic.KEYBRIDGE_PACKAGE, 12, "1.2.0",
            SHA_1, 500_000L, APK_KB, REL_KB, 550, 1, 0, 0, 0);
        UpdateManifestLogic.PackageRelease kbBadProto = makePkg(
            UpdateManifestLogic.ID_KEYBRIDGE, UpdateManifestLogic.KEYBRIDGE_PACKAGE, 13, "2.0.0",
            SHA_1, 500_000L, APK_KB, REL_KB, 550, 2, 0, 0, 0);
        UpdateManifestLogic.PackageRelease kbNeedHost = makePkg(
            UpdateManifestLogic.ID_KEYBRIDGE, UpdateManifestLogic.KEYBRIDGE_PACKAGE, 14, "1.3.0",
            SHA_1, 500_000L, APK_KB, REL_KB, 700, 1, 0, 0, 0);

        /* 1. Not installed + compatible -> NOT_INSTALLED, zero nag, direct download preserved for 1-tap install */
        ComponentHubLogic.ComponentStatus kbNotInst = ComponentHubLogic.evaluateCompanionApk(
            UpdateManifestLogic.ID_KEYBRIDGE, ComponentHubLogic.LocalPackageStatus.NOT_INSTALLED,
            0, "", 0, 0, 0, true, 600, 1, 1, kbCompatNew, empty, false);
        check(kbNotInst.state == ComponentHubLogic.InstallState.NOT_INSTALLED && !kbNotInst.installed
            && !kbNotInst.actionableUpdate && kbNotInst.hasDirectDownload()
            && APK_KB.equals(kbNotInst.downloadUrl) && kbNotInst.availableCode == 12
            && kbNotInst.detailNote.isEmpty(),
            "keybridge NOT_INSTALLED ignores stale breaker, zero nag, preserves 1-tap install metadata");

        /* 2. Not installed + incompatible protocol -> NOT_INSTALLED, downloadUrl cleared, detailNote explains host update */
        ComponentHubLogic.ComponentStatus kbNotInstIncompat = ComponentHubLogic.evaluateCompanionApk(
            UpdateManifestLogic.ID_KEYBRIDGE, ComponentHubLogic.LocalPackageStatus.NOT_INSTALLED,
            0, "", 0, 0, 0, false, 600, 1, 1, kbBadProto, empty, true);
        check(kbNotInstIncompat.state == ComponentHubLogic.InstallState.NOT_INSTALLED
            && !kbNotInstIncompat.actionableUpdate && kbNotInstIncompat.downloadUrl.isEmpty()
            && !kbNotInstIncompat.detailNote.isEmpty(),
            "keybridge NOT_INSTALLED + incompatible protocol suppresses direct download with note");

        /* 3. Installed OK + compatible newer -> UPDATE_AVAILABLE, actionableUpdate=true */
        ComponentHubLogic.ComponentStatus kbUpd = ComponentHubLogic.evaluateCompanionApk(
            UpdateManifestLogic.ID_KEYBRIDGE, ComponentHubLogic.LocalPackageStatus.OK,
            10, "1.0.0", 1, 0, 0, false, 600, 1, 1, kbCompatNew, empty, false);
        check(kbUpd.state == ComponentHubLogic.InstallState.UPDATE_AVAILABLE && kbUpd.actionableUpdate
            && !kbUpd.skipped && "12".equals(kbUpd.skipVersionKey) && kbUpd.hasDirectDownload(),
            "keybridge installed OK + newer compatible -> UPDATE_AVAILABLE");

        /* 4. Installed OK + skipped newer -> UPDATE_AVAILABLE, skipped=true, actionableUpdate=false */
        Map<String, String> skipKb12 = ComponentHubLogic.withSkipped(empty, UpdateManifestLogic.ID_KEYBRIDGE, "12");
        ComponentHubLogic.ComponentStatus kbSkip = ComponentHubLogic.evaluateCompanionApk(
            UpdateManifestLogic.ID_KEYBRIDGE, ComponentHubLogic.LocalPackageStatus.OK,
            10, "1.0.0", 1, 0, 0, false, 600, 1, 1, kbCompatNew, skipKb12, false);
        check(kbSkip.state == ComponentHubLogic.InstallState.UPDATE_AVAILABLE && kbSkip.skipped
            && !kbSkip.actionableUpdate, "keybridge skipped suppresses actionableUpdate");

        /* 5. Installed OK + incompatible newer (protocol mismatch OR minHostVersionCode) -> REQUIRES_HOST_UPDATE */
        ComponentHubLogic.ComponentStatus kbReqHostProto = ComponentHubLogic.evaluateCompanionApk(
            UpdateManifestLogic.ID_KEYBRIDGE, ComponentHubLogic.LocalPackageStatus.OK,
            10, "1.0.0", 1, 0, 0, false, 600, 1, 1, kbBadProto, empty, false);
        check(kbReqHostProto.state == ComponentHubLogic.InstallState.REQUIRES_HOST_UPDATE
            && !kbReqHostProto.actionableUpdate && kbReqHostProto.downloadUrl.isEmpty(),
            "keybridge remote protocol mismatch -> REQUIRES_HOST_UPDATE");

        ComponentHubLogic.ComponentStatus kbReqHostCode = ComponentHubLogic.evaluateCompanionApk(
            UpdateManifestLogic.ID_KEYBRIDGE, ComponentHubLogic.LocalPackageStatus.OK,
            10, "1.0.0", 1, 0, 0, false, 600, 1, 1, kbNeedHost, empty, false);
        check(kbReqHostCode.state == ComponentHubLogic.InstallState.REQUIRES_HOST_UPDATE
            && !kbReqHostCode.actionableUpdate && kbReqHostCode.downloadUrl.isEmpty(),
            "keybridge remote minHostVersionCode > host -> REQUIRES_HOST_UPDATE");

        /* 6. Installed OK + same version -> INSTALLED_OK */
        ComponentHubLogic.ComponentStatus kbSame = ComponentHubLogic.evaluateCompanionApk(
            UpdateManifestLogic.ID_KEYBRIDGE, ComponentHubLogic.LocalPackageStatus.OK,
            12, "1.2.0", 1, 0, 0, false, 600, 1, 1, kbCompatNew, empty, false);
        check(kbSame.state == ComponentHubLogic.InstallState.INSTALLED_OK && !kbSame.actionableUpdate,
            "keybridge same version -> INSTALLED_OK");

        /* 7. Local anomalies prioritized FIRST even when newer remote exists */
        Object[][] kbAnomalyCases = {
            { ComponentHubLogic.LocalPackageStatus.SIGNATURE_MISMATCH, 1, false, ComponentHubLogic.InstallState.SIGNATURE_MISMATCH, "sig mismatch" },
            { ComponentHubLogic.LocalPackageStatus.UID_INVALID, 1, false, ComponentHubLogic.InstallState.SIGNATURE_MISMATCH, "uid invalid -> sig mismatch" },
            { ComponentHubLogic.LocalPackageStatus.DISABLED, 1, false, ComponentHubLogic.InstallState.DISABLED, "disabled" },
            { ComponentHubLogic.LocalPackageStatus.OK, 1, true, ComponentHubLogic.InstallState.BREAKER_TRIPPED, "breaker tripped" },
            { ComponentHubLogic.LocalPackageStatus.OK, 2, false, ComponentHubLogic.InstallState.INCOMPATIBLE_SPI, "local protocol mismatch" }
        };
        for (Object[] tc : kbAnomalyCases) {
            ComponentHubLogic.ComponentStatus st = ComponentHubLogic.evaluateCompanionApk(
                UpdateManifestLogic.ID_KEYBRIDGE, (ComponentHubLogic.LocalPackageStatus) tc[0],
                10, "1.0.0", (Integer) tc[1], 0, 0, (Boolean) tc[2],
                600, 1, 1, kbCompatNew, empty, false);
            check(st.state == tc[3] && !st.actionableUpdate && st.installed,
                "keybridge local anomaly priority: " + tc[4]);
        }

        /* ---------- DESKTOP (SPI RANGE GATES) ---------- */
        UpdateManifestLogic.PackageRelease dtCompat = makePkg(
            UpdateManifestLogic.ID_DESKTOP, UpdateManifestLogic.DESKTOP_PACKAGE, 5, "0.5.0",
            SHA_2, 2_000_000L, APK_DT, REL_DT, 600, 0, 2, 1, 2);
        UpdateManifestLogic.PackageRelease dtSpiTooHigh = makePkg(
            UpdateManifestLogic.ID_DESKTOP, UpdateManifestLogic.DESKTOP_PACKAGE, 6, "0.6.0",
            SHA_2, 2_000_000L, APK_DT, REL_DT, 600, 0, 3, 2, 3);
        UpdateManifestLogic.PackageRelease dtSpiTooLow = makePkg(
            UpdateManifestLogic.ID_DESKTOP, UpdateManifestLogic.DESKTOP_PACKAGE, 6, "0.6.0",
            SHA_2, 2_000_000L, APK_DT, REL_DT, 600, 0, 1, 1, 2);
        UpdateManifestLogic.PackageRelease dtMinHostSpiHigh = makePkg(
            UpdateManifestLogic.ID_DESKTOP, UpdateManifestLogic.DESKTOP_PACKAGE, 6, "0.6.0",
            SHA_2, 2_000_000L, APK_DT, REL_DT, 600, 0, 2, 3, 3);
        UpdateManifestLogic.PackageRelease dtMaxHostSpiLow = makePkg(
            UpdateManifestLogic.ID_DESKTOP, UpdateManifestLogic.DESKTOP_PACKAGE, 6, "0.6.0",
            SHA_2, 2_000_000L, APK_DT, REL_DT, 600, 0, 2, 1, 1);

        /* Host supports SPI [2..2] (minSupported=2, hostSpi=2) */
        ComponentHubLogic.ComponentStatus dtUpd = ComponentHubLogic.evaluateCompanionApk(
            UpdateManifestLogic.ID_DESKTOP, ComponentHubLogic.LocalPackageStatus.OK,
            4, "0.4.0", 2, 1, 2, false, 600, 2, 2, dtCompat, empty, false);
        check(dtUpd.state == ComponentHubLogic.InstallState.UPDATE_AVAILABLE && dtUpd.actionableUpdate
            && dtUpd.hasDirectDownload(), "desktop compatible SPI update");

        UpdateManifestLogic.PackageRelease[] incompatRemotes = {
            dtSpiTooHigh, dtSpiTooLow, dtMinHostSpiHigh, dtMaxHostSpiLow
        };
        for (int i = 0; i < incompatRemotes.length; i++) {
            ComponentHubLogic.ComponentStatus st = ComponentHubLogic.evaluateCompanionApk(
                UpdateManifestLogic.ID_DESKTOP, ComponentHubLogic.LocalPackageStatus.OK,
                4, "0.4.0", 2, 1, 2, false, 600, 2, 2, incompatRemotes[i], empty, false);
            check(st.state == ComponentHubLogic.InstallState.REQUIRES_HOST_UPDATE
                && !st.actionableUpdate && st.downloadUrl.isEmpty(),
                "desktop incompatible remote SPI case #" + i + " -> REQUIRES_HOST_UPDATE");
        }

        /* Local installed desktop SPI incompatibilities */
        int[][] localIncompatSpi = {
            { 1, 1, 2 }, /* installedSpi 1 < minSupportedHostSpi 2 */
            { 3, 1, 3 }, /* installedSpi 3 > hostSpi 2 */
            { 2, 3, 3 }, /* installedMinHostSpi 3 > hostSpi 2 */
            { 2, 1, 1 }  /* installedMaxHostSpi 1 < hostSpi 2 */
        };
        for (int i = 0; i < localIncompatSpi.length; i++) {
            ComponentHubLogic.ComponentStatus st = ComponentHubLogic.evaluateCompanionApk(
                UpdateManifestLogic.ID_DESKTOP, ComponentHubLogic.LocalPackageStatus.OK,
                4, "0.4.0", localIncompatSpi[i][0], localIncompatSpi[i][1], localIncompatSpi[i][2],
                false, 600, 2, 2, dtCompat, empty, false);
            check(st.state == ComponentHubLogic.InstallState.INCOMPATIBLE_SPI && !st.actionableUpdate,
                "desktop local SPI incompatible case #" + i);
        }
    }

    private static void testEvaluateAquicastBundle() {
        Map<String, String> empty = Collections.emptyMap();

        /* Not installed -> never nags */
        ComponentHubLogic.ComponentStatus notInst = ComponentHubLogic.evaluateAquicastBundle(
            false, "", "", "2026.12", SHA_2, "2026-12-25", "Cast UI", empty);
        check(notInst.state == ComponentHubLogic.InstallState.NOT_INSTALLED && !notInst.installed
            && !notInst.actionableUpdate && notInst.kind == ComponentHubLogic.ComponentKind.MANAGED_BUNDLE,
            "aquicast not installed -> zero nag");

        /* Installed matching sha (case-insensitive) -> INSTALLED_OK */
        ComponentHubLogic.ComponentStatus matchSha = ComponentHubLogic.evaluateAquicastBundle(
            true, "2026.12", SHA_1.toUpperCase(), "2026.12", SHA_1, "2026-12-25", "Cast UI", empty);
        check(matchSha.state == ComponentHubLogic.InstallState.INSTALLED_OK && !matchSha.actionableUpdate,
            "aquicast matching sha -> INSTALLED_OK");

        /* Installed differing sha -> UPDATE_AVAILABLE */
        ComponentHubLogic.ComponentStatus diffSha = ComponentHubLogic.evaluateAquicastBundle(
            true, "2026.12", SHA_1, "2026.12", SHA_2, "2026-12-25", "Hotfix", empty);
        check(diffSha.state == ComponentHubLogic.InstallState.UPDATE_AVAILABLE && diffSha.actionableUpdate
            && SHA_2.equals(diffSha.skipVersionKey), "aquicast differing sha -> UPDATE_AVAILABLE");

        /* Skipped by sha key */
        Map<String, String> skipSha2 = ComponentHubLogic.withSkipped(empty, UpdateManifestLogic.ID_AQUICAST, SHA_2);
        ComponentHubLogic.ComponentStatus skipped = ComponentHubLogic.evaluateAquicastBundle(
            true, "2026.12", SHA_1, "2026.12", SHA_2, "2026-12-25", "Hotfix", skipSha2);
        check(skipped.state == ComponentHubLogic.InstallState.UPDATE_AVAILABLE && skipped.skipped
            && !skipped.actionableUpdate, "aquicast skipped update");

        /* Installed differing version when sha omitted */
        ComponentHubLogic.ComponentStatus diffVer = ComponentHubLogic.evaluateAquicastBundle(
            true, "2026.11", "", "2026.12", "", "2026-12-25", "Release", empty);
        check(diffVer.state == ComponentHubLogic.InstallState.UPDATE_AVAILABLE && diffVer.actionableUpdate
            && "2026.12".equals(diffVer.skipVersionKey), "aquicast differing version without sha");

        /* Installed with no remote info -> INSTALLED_OK */
        ComponentHubLogic.ComponentStatus noRem = ComponentHubLogic.evaluateAquicastBundle(
            true, "2026.11", SHA_1, "", "", "", "", empty);
        check(noRem.state == ComponentHubLogic.InstallState.INSTALLED_OK && !noRem.actionableUpdate,
            "aquicast no remote -> INSTALLED_OK");
    }

    private static void testEvaluateManagedBase() {
        UpdateManifestLogic.BaseRelease remote = new UpdateManifestLogic.BaseRelease(
            REV_NEW, "2026-12-25", "Base update EN", "基础环境更新");
        Map<String, String> empty = Collections.emptyMap();

        /* 0 Nix instances -> NOT_INSTALLED */
        ComponentHubLogic.ComponentStatus zero = ComponentHubLogic.evaluateManagedBase(
            0, Collections.emptyList(), remote, empty, false);
        check(zero.state == ComponentHubLogic.InstallState.NOT_INSTALLED && !zero.installed
            && !zero.actionableUpdate && zero.kind == ComponentHubLogic.ComponentKind.GUEST_BASE,
            "managed base 0 nix instances -> NOT_INSTALLED");

        /* Legacy instances with empty / null / invalid revs -> INSTALLED_OK, ZERO nag! */
        ComponentHubLogic.ComponentStatus legacyOnly = ComponentHubLogic.evaluateManagedBase(
            3, Arrays.asList("", null, "UNKNOWN_REV"), remote, empty, false);
        check(legacyOnly.state == ComponentHubLogic.InstallState.INSTALLED_OK && legacyOnly.installed
            && !legacyOnly.actionableUpdate && "unknown=3".equals(legacyOnly.detailNote),
            "managed base legacy instances never nag");

        /* List shorter than nixInstanceCount counts missing slots as unknown, not outdated */
        ComponentHubLogic.ComponentStatus mixedCurrent = ComponentHubLogic.evaluateManagedBase(
            2, Collections.singletonList(REV_NEW), remote, empty, false);
        check(mixedCurrent.state == ComponentHubLogic.InstallState.INSTALLED_OK && !mixedCurrent.actionableUpdate
            && REV_NEW.substring(0, 7).equals(mixedCurrent.installedVersion),
            "managed base 1 up-to-date + 1 legacy -> INSTALLED_OK");

        /* Mixed legacy + outdated known rev -> UPDATE_AVAILABLE */
        ComponentHubLogic.ComponentStatus mixedOutdated = ComponentHubLogic.evaluateManagedBase(
            3, Arrays.asList("", REV_OLD, REV_NEW), remote, empty, true);
        check(mixedOutdated.state == ComponentHubLogic.InstallState.UPDATE_AVAILABLE && mixedOutdated.actionableUpdate
            && !mixedOutdated.skipped && REV_NEW.equals(mixedOutdated.skipVersionKey)
            && mixedOutdated.installedVersion.endsWith("...")
            && "outdated=1/3,unknown=1".equals(mixedOutdated.detailNote)
            && "基础环境更新".equals(mixedOutdated.releaseSummary),
            "managed base 1 outdated + 1 current + 1 legacy -> UPDATE_AVAILABLE");

        /* Skipped base rev */
        Map<String, String> skipRev = ComponentHubLogic.withSkipped(empty, UpdateManifestLogic.ID_MANAGED_BASE, REV_NEW);
        ComponentHubLogic.ComponentStatus skipped = ComponentHubLogic.evaluateManagedBase(
            1, Collections.singletonList(REV_OLD), remote, skipRev, false);
        check(skipped.state == ComponentHubLogic.InstallState.UPDATE_AVAILABLE && skipped.skipped
            && !skipped.actionableUpdate, "managed base skipped rev suppresses actionableUpdate");

        /* Null remote base -> INSTALLED_OK */
        ComponentHubLogic.ComponentStatus nullRemote = ComponentHubLogic.evaluateManagedBase(
            1, Collections.singletonList(REV_OLD), null, empty, false);
        check(nullRemote.state == ComponentHubLogic.InstallState.INSTALLED_OK && !nullRemote.actionableUpdate,
            "managed base null remote -> INSTALLED_OK");
    }

    private static void testEvaluateGpuDriverSummary() {
        Map<String, String> empty = Collections.emptyMap();

        ComponentHubLogic.ComponentStatus hostOnly = ComponentHubLogic.evaluateGpuDriverSummary(
            true, "v26.0", "v27.0", 0, "", false, empty);
        check(hostOnly.state == ComponentHubLogic.InstallState.UPDATE_AVAILABLE && hostOnly.actionableUpdate
            && "host:v27.0".equals(hostOnly.skipVersionKey) && "v27.0".equals(hostOnly.availableVersion),
            "gpu host-only update");

        ComponentHubLogic.ComponentStatus guestOnly = ComponentHubLogic.evaluateGpuDriverSummary(
            false, "v27.0", "v27.0", 2, "v27.1", false, empty);
        check(guestOnly.state == ComponentHubLogic.InstallState.UPDATE_AVAILABLE && guestOnly.actionableUpdate
            && "guest:v27.1".equals(guestOnly.skipVersionKey), "gpu guest-only update");

        ComponentHubLogic.ComponentStatus both = ComponentHubLogic.evaluateGpuDriverSummary(
            true, "v26.0", "v27.0", 1, "v27.1", false, empty);
        check(both.state == ComponentHubLogic.InstallState.UPDATE_AVAILABLE && both.actionableUpdate
            && "host:v27.0|guest:v27.1".equals(both.skipVersionKey)
            && "v27.0 / v27.1".equals(both.availableVersion), "gpu combined host+guest skip key");

        /* Skip key with '|' must survive SkipVersionMap serialize -> parse round-trip */
        Map<String, String> skipGpu = ComponentHubLogic.SkipVersionMap.withSkipped(
            empty, UpdateManifestLogic.ID_GPU_DRIVER, both.skipVersionKey);
        Map<String, String> roundTripped = ComponentHubLogic.SkipVersionMap.parseSkippedVersions(
            ComponentHubLogic.SkipVersionMap.serializeSkippedVersions(skipGpu));
        ComponentHubLogic.ComponentStatus bothSkipped = ComponentHubLogic.evaluateGpuDriverSummary(
            true, "v26.0", "v27.0", 1, "v27.1", false, roundTripped);
        check(bothSkipped.state == ComponentHubLogic.InstallState.UPDATE_AVAILABLE && bothSkipped.skipped
            && !bothSkipped.actionableUpdate, "gpu combined skip key round-trips through SkipVersionMap");

        ComponentHubLogic.ComponentStatus setupGap = ComponentHubLogic.evaluateGpuDriverSummary(
            false, "", "v27.0", 0, "v27.0", true, empty);
        check(setupGap.state == ComponentHubLogic.InstallState.NEEDS_SETUP && !setupGap.actionableUpdate
            && !setupGap.installed, "gpu setup gap -> NEEDS_SETUP without nag");

        ComponentHubLogic.ComponentStatus ok = ComponentHubLogic.evaluateGpuDriverSummary(
            false, "v27.0", "v27.0", 0, "v27.0", false, empty);
        check(ok.state == ComponentHubLogic.InstallState.INSTALLED_OK && !ok.actionableUpdate && ok.installed,
            "gpu up-to-date -> INSTALLED_OK");
    }

    private static void testEvaluateAppCompatRules() {
        ComponentHubLogic.ComponentStatus cached = ComponentHubLogic.evaluateAppCompatRules(1766654400000L, true);
        check(cached.tier == ComponentHubLogic.UpdateTier.SILENT_DATA
            && cached.kind == ComponentHubLogic.ComponentKind.DATA_RULES
            && cached.state == ComponentHubLogic.InstallState.INSTALLED_OK
            && cached.installed && !cached.actionableUpdate
            && "cached".equals(cached.installedVersion)
            && "1766654400000".equals(cached.detailNote), "app_compat cached copy is SILENT_DATA, zero nag");

        ComponentHubLogic.ComponentStatus bundled = ComponentHubLogic.evaluateAppCompatRules(0L, false);
        check(bundled.tier == ComponentHubLogic.UpdateTier.SILENT_DATA
            && bundled.state == ComponentHubLogic.InstallState.INSTALLED_OK
            && !bundled.actionableUpdate && "bundled".equals(bundled.installedVersion)
            && bundled.detailNote.isEmpty(), "app_compat bundled copy is SILENT_DATA, zero nag");
    }

    private static void testPassiveCheckEligibilityMatrix() {
        long cd = ComponentHubLogic.DEFAULT_PASSIVE_COOLDOWN_MS;
        check(cd == 12L * 3600L * 1000L, "DEFAULT_PASSIVE_COOLDOWN_MS == 12h");

        long t0 = 1_700_000_000_000L;
        /* { auto, wifiOnly, conn, unmetered, lastMs, nowMs, cdMs, expectedRun, expectedReason } */
        Object[][] cases = {
            { false, false, true, true, 0L, t0, cd, false, "disabled" },
            { true, false, false, true, 0L, t0, cd, false, "offline" },
            { true, true, true, false, 0L, t0, cd, false, "metered_network" },
            { true, false, true, false, 0L, t0, cd, true, "never_checked" },
            { true, true, true, true, 0L, t0, cd, true, "never_checked" },
            { true, true, true, true, -5L, t0, cd, true, "never_checked" },
            { true, true, true, true, t0, t0 - 1000L, cd, true, "clock_skew_refresh" },
            { true, true, true, true, t0, t0, cd, false, "cooldown" },
            { true, true, true, true, t0, t0 + cd - 1L, cd, false, "cooldown" },
            { true, true, true, true, t0, t0 + cd, cd, true, "cooldown_elapsed" },
            { true, true, true, true, t0, t0 + cd + 5000L, cd, true, "cooldown_elapsed" }
        };
        for (int i = 0; i < cases.length; i++) {
            Object[] tc = cases[i];
            ComponentHubLogic.PassiveCheckDecision d = ComponentHubLogic.evaluatePassiveCheckEligibility(
                (Boolean) tc[0], (Boolean) tc[1], (Boolean) tc[2], (Boolean) tc[3],
                (Long) tc[4], (Long) tc[5], (Long) tc[6]);
            check(d.shouldRun == (Boolean) tc[7] && tc[8].equals(d.reason),
                "passive check case #" + i + " expected (" + tc[7] + ", " + tc[8]
                    + ") got (" + d.shouldRun + ", " + d.reason + ")");
        }
    }

    private static void testSummarizeAndHomeBannerFingerprint() {
        Map<String, String> empty = Collections.emptyMap();
        UpdateManifestLogic.PackageRelease hostPkg = makePkg(
            UpdateManifestLogic.ID_ORONIX, UpdateManifestLogic.HOST_PACKAGE, 600, "0.6.0",
            SHA_1, 10_000_000L, APK_ORONIX, REL_ORONIX, 0, 0, 0, 0, 0);
        UpdateManifestLogic.PackageRelease kbPkg = makePkg(
            UpdateManifestLogic.ID_KEYBRIDGE, UpdateManifestLogic.KEYBRIDGE_PACKAGE, 12, "1.2.0",
            SHA_1, 400_000L, APK_KB, REL_KB, 500, 1, 0, 0, 0);
        UpdateManifestLogic.PackageRelease dtBadPkg = makePkg(
            UpdateManifestLogic.ID_DESKTOP, UpdateManifestLogic.DESKTOP_PACKAGE, 9, "0.9.0",
            SHA_2, 2_000_000L, APK_DT, REL_DT, 999, 0, 1, 1, 1);

        ComponentHubLogic.ComponentStatus hostUpd = ComponentHubLogic.evaluateSelfApp(550, "0.5.5", hostPkg, empty, false);
        ComponentHubLogic.ComponentStatus kbUpd = ComponentHubLogic.evaluateCompanionApk(
            UpdateManifestLogic.ID_KEYBRIDGE, ComponentHubLogic.LocalPackageStatus.OK,
            10, "1.0.0", 1, 0, 0, false, 550, 1, 1, kbPkg, empty, false);
        ComponentHubLogic.ComponentStatus dtReqHost = ComponentHubLogic.evaluateCompanionApk(
            UpdateManifestLogic.ID_DESKTOP, ComponentHubLogic.LocalPackageStatus.OK,
            5, "0.5.0", 1, 1, 1, false, 550, 1, 1, dtBadPkg, empty, false);
        ComponentHubLogic.ComponentStatus aqNotInst = ComponentHubLogic.evaluateAquicastBundle(
            false, "", "", "2026.12", SHA_2, "", "", empty);
        ComponentHubLogic.ComponentStatus gpuGap = ComponentHubLogic.evaluateGpuDriverSummary(
            false, "", "v27.0", 0, "", true, empty);
        ComponentHubLogic.ComponentStatus compatSilent = ComponentHubLogic.evaluateAppCompatRules(1000L, true);
        ComponentHubLogic.ComponentStatus baseSkipped = ComponentHubLogic.evaluateManagedBase(
            1, Collections.singletonList(REV_OLD),
            new UpdateManifestLogic.BaseRelease(REV_NEW, "2026-12-25", "Base", ""),
            ComponentHubLogic.withSkipped(empty, UpdateManifestLogic.ID_MANAGED_BASE, REV_NEW), false);

        List<ComponentHubLogic.ComponentStatus> orderA = Arrays.asList(
            hostUpd, kbUpd, dtReqHost, aqNotInst, gpuGap, compatSilent, baseSkipped);
        List<ComponentHubLogic.ComponentStatus> orderB = Arrays.asList(
            baseSkipped, compatSilent, gpuGap, aqNotInst, dtReqHost, kbUpd, hostUpd);

        ComponentHubLogic.HubSummary sumA = ComponentHubLogic.summarize(orderA, "");
        ComponentHubLogic.HubSummary sumB = ComponentHubLogic.summarize(orderB, "");
        check(sumA.actionableUpdateCount == 2, "only installed non-skipped UPDATE_AVAILABLE counted");
        check(Arrays.asList("keybridge", "oronix").equals(sumA.actionableIds), "actionableIds sorted deterministically");
        check("keybridge:12;oronix:600".equals(sumA.bannerFingerprint), "deterministic banner fingerprint");
        check(sumA.bannerFingerprint.equals(sumB.bannerFingerprint)
            && sumA.actionableIds.equals(sumB.actionableIds), "summary invariant to input list order");
        check(sumA.shouldShowHomeBanner, "banner shown when not dismissed");

        /* Dismissed matching exact fingerprint -> hidden */
        ComponentHubLogic.HubSummary dismissed = ComponentHubLogic.summarize(orderA, sumA.bannerFingerprint);
        check(!dismissed.shouldShowHomeBanner && dismissed.actionableUpdateCount == 2,
            "banner hidden when dismissedHomeFingerprint matches");

        /* New update appears -> fingerprint changes -> banner reappears */
        ComponentHubLogic.ComponentStatus gpuUpd = ComponentHubLogic.evaluateGpuDriverSummary(
            true, "v26.0", "v27.0", 0, "", false, empty);
        ComponentHubLogic.HubSummary withGpu = ComponentHubLogic.summarize(
            Arrays.asList(hostUpd, kbUpd, gpuUpd), sumA.bannerFingerprint);
        check(withGpu.actionableUpdateCount == 3 && withGpu.shouldShowHomeBanner
            && !withGpu.bannerFingerprint.equals(sumA.bannerFingerprint),
            "banner reappears automatically when new actionable update arrives");

        /* Zero actionable -> never shown */
        ComponentHubLogic.HubSummary none = ComponentHubLogic.summarize(
            Arrays.asList(dtReqHost, aqNotInst, gpuGap, compatSilent, baseSkipped), "");
        check(none.actionableUpdateCount == 0 && !none.shouldShowHomeBanner
            && none.bannerFingerprint.isEmpty() && none.actionableIds.isEmpty(),
            "zero actionable updates -> empty fingerprint and banner hidden");
    }

    private static void testSkipVersionMapCodecAndBounds() {
        Map<String, String> m = Collections.emptyMap();
        m = ComponentHubLogic.SkipVersionMap.withSkipped(m, "oronix", "600");
        m = ComponentHubLogic.SkipVersionMap.withSkipped(m, "gpu_driver", "host:v27.0|guest:v27.1");
        m = ComponentHubLogic.SkipVersionMap.withSkipped(m, "managed_base", REV_NEW);

        String wire = ComponentHubLogic.SkipVersionMap.serializeSkippedVersions(m);
        Map<String, String> parsed = ComponentHubLogic.SkipVersionMap.parseSkippedVersions(wire);
        check(parsed.size() == 3, "3 skip entries round-tripped");
        check("600".equals(parsed.get("oronix")), "oronix skip round-tripped");
        check("host:v27.0|guest:v27.1".equals(parsed.get("gpu_driver")), "pipe inside GPU skip key preserved");
        check(REV_NEW.equals(parsed.get("managed_base")), "base rev skip round-tripped");

        /* Control characters / newline injection stripped safely */
        Map<String, String> injected = ComponentHubLogic.withSkipped(
            Collections.emptyMap(), "oro\nnix\r\t", "600\nevil=999\r\0");
        String injectedWire = ComponentHubLogic.serializeSkippedVersions(injected);
        check(!injectedWire.contains("\n"), "newline injection stripped from single entry");
        Map<String, String> injectedParsed = ComponentHubLogic.parseSkippedVersions(injectedWire);
        check(injectedParsed.size() == 1 && "600evil=999".equals(injectedParsed.get("oronix")),
            "control chars stripped without creating extra entry");

        /* Malformed lines tolerated gracefully */
        Map<String, String> messy = ComponentHubLogic.parseSkippedVersions(
            "\n=no_id\nno_eq\nempty_val=\nkeybridge=12\r\n   \ndesktop=5=extra\n");
        check(messy.size() == 2 && "12".equals(messy.get("keybridge"))
            && "5=extra".equals(messy.get("desktop")), "malformed lines ignored, valid lines preserved");

        /* withoutSkipped removes entry */
        Map<String, String> removed = ComponentHubLogic.SkipVersionMap.withoutSkipped(parsed, "gpu_driver");
        check(removed.size() == 2 && !removed.containsKey("gpu_driver") && removed.containsKey("oronix"),
            "withoutSkipped removes target id only");

        /* Bounded at MAX_SKIPPED_ENTRIES (32) with oldest eviction */
        Map<String, String> bounded = new LinkedHashMap<>();
        for (int i = 0; i < ComponentHubLogic.MAX_SKIPPED_ENTRIES + 8; i++) {
            bounded = ComponentHubLogic.withSkipped(bounded, "comp_" + i, "v" + i);
        }
        check(bounded.size() == ComponentHubLogic.MAX_SKIPPED_ENTRIES, "bounded to MAX_SKIPPED_ENTRIES (32)");
        check(!bounded.containsKey("comp_0") && !bounded.containsKey("comp_7"), "oldest 8 entries evicted");
        check("v39".equals(bounded.get("comp_39")) && "v8".equals(bounded.get("comp_8")), "newest 32 entries retained");
    }
}
