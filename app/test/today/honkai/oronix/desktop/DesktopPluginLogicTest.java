package today.honkai.oronix.desktop;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import today.honkai.oronix.desktop.DesktopPluginLogic.BreakerDecision;
import today.honkai.oronix.desktop.DesktopPluginLogic.BreakerState;
import today.honkai.oronix.desktop.DesktopPluginLogic.DesktopPluginStatus;
import today.honkai.oronix.desktop.DesktopPluginLogic.ZipAuditResult;
import today.honkai.oronix.desktop.spi.DesktopPluginDescriptor;
import today.honkai.oronix.desktop.spi.DesktopSpiVersion;

public final class DesktopPluginLogicTest {
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    private static void testPackagePolicyL4() {
        check(DesktopPluginLogic.validatePackagePolicy(0, 0, 0, 0, 0, 0, false, false, false)
            == DesktopPluginStatus.OK, "clean release plugin passes L4");
        check(DesktopPluginLogic.validatePackagePolicy(0, 0, 0, 0, 0, 0, false, true, true)
            == DesktopPluginStatus.OK, "debuggable plugin allowed on debuggable host");
        check(DesktopPluginLogic.validatePackagePolicy(1, 0, 0, 0, 0, 0, false, false, false)
            == DesktopPluginStatus.PERMISSION_VIOLATION, "requested permission rejected");
        check(DesktopPluginLogic.validatePackagePolicy(0, 1, 0, 0, 0, 0, false, false, false)
            == DesktopPluginStatus.PERMISSION_VIOLATION, "declared permission rejected");
        check(DesktopPluginLogic.validatePackagePolicy(0, 0, 1, 0, 0, 0, false, false, false)
            == DesktopPluginStatus.COMPONENT_VIOLATION, "activity component rejected");
        check(DesktopPluginLogic.validatePackagePolicy(0, 0, 0, 1, 0, 0, false, false, false)
            == DesktopPluginStatus.COMPONENT_VIOLATION, "service component rejected");
        check(DesktopPluginLogic.validatePackagePolicy(0, 0, 0, 0, 1, 0, false, false, false)
            == DesktopPluginStatus.COMPONENT_VIOLATION, "receiver component rejected");
        check(DesktopPluginLogic.validatePackagePolicy(0, 0, 0, 0, 0, 1, false, false, false)
            == DesktopPluginStatus.COMPONENT_VIOLATION, "provider component rejected");
        check(DesktopPluginLogic.validatePackagePolicy(0, 0, 0, 0, 0, 0, true, false, false)
            == DesktopPluginStatus.STORAGE_UNSAFE, "external storage flag rejected");
        check(DesktopPluginLogic.validatePackagePolicy(0, 0, 0, 0, 0, 0, false, false, true)
            == DesktopPluginStatus.DEBUGGABLE_REJECTED, "debuggable plugin rejected on release host");
    }

    private static void testManifestMetadataAndSpiNegotiationL5() {
        /* Factory class name whitelist + regex */
        check(DesktopPluginLogic.isValidFactoryClassName(
            "today.honkai.oronix.desktop.OronixDesktopFactory"), "valid top-level factory class");
        check(DesktopPluginLogic.isValidFactoryClassName(
            "today.honkai.oronix.desktop.plugin.Factory_v1$Inner"), "valid nested factory class");
        check(!DesktopPluginLogic.isValidFactoryClassName(null), "null factory rejected");
        check(!DesktopPluginLogic.isValidFactoryClassName(""), "empty factory rejected");
        check(!DesktopPluginLogic.isValidFactoryClassName(
            DesktopSpiVersion.PLUGIN_CLASS_PREFIX), "bare prefix rejected");
        check(!DesktopPluginLogic.isValidFactoryClassName(
            "today.honkai.oronix.desktop.spi.FakeFactory"), "spi package spoofing rejected");
        check(!DesktopPluginLogic.isValidFactoryClassName(
            "today.honkai.oronix.MainActivity"), "host package class rejected");
        check(!DesktopPluginLogic.isValidFactoryClassName(
            "com.evil.today.honkai.oronix.desktop.Factory"), "non-prefix spoofing rejected");
        check(!DesktopPluginLogic.isValidFactoryClassName(
            "today.honkai.oronix.desktop.Bad..Class"), "double dot rejected");
        check(!DesktopPluginLogic.isValidFactoryClassName(
            "today.honkai.oronix.desktop.TrailingDot."), "trailing dot rejected");
        check(!DesktopPluginLogic.isValidFactoryClassName(
            "today.honkai.oronix.desktop.Bad-Dash"), "dash char rejected");
        check(!DesktopPluginLogic.isValidFactoryClassName(
            "today.honkai.oronix.desktop.Bad Space"), "space char rejected");
        StringBuilder tooLong = new StringBuilder(DesktopSpiVersion.PLUGIN_CLASS_PREFIX);
        while (tooLong.length() <= DesktopPluginLogic.MAX_FACTORY_CLASS_LEN) tooLong.append('A');
        check(!DesktopPluginLogic.isValidFactoryClassName(tooLong.toString()), "overlength factory rejected");

        /* SPI version negotiation */
        check(DesktopPluginLogic.checkSpiCompatibility(1, 1, 0), "v1 min=1 max=unbounded ok");
        check(DesktopPluginLogic.checkSpiCompatibility(1, 1, 1), "v1 min=1 max=1 ok");
        check(DesktopPluginLogic.checkSpiCompatibility(1, 1, 2), "v1 min=1 max=2 ok");
        check(!DesktopPluginLogic.checkSpiCompatibility(0, 1, 0), "plugin spi 0 rejected");
        check(!DesktopPluginLogic.checkSpiCompatibility(2, 1, 0), "plugin spi > host spi rejected");
        check(!DesktopPluginLogic.checkSpiCompatibility(1, 2, 0), "minHost > host rejected");
        check(!DesktopPluginLogic.checkSpiCompatibility(1, 0, 0), "minHost <= 0 rejected");
        check(!DesktopPluginLogic.checkSpiCompatibility(1, 1, -1), "negative maxHost rejected");
        check(!DesktopPluginLogic.checkSpiCompatibility(2, 2, 1, 2, 1), "maxHost < minHost rejected");
        check(!DesktopPluginLogic.checkSpiCompatibility(1, 1, 1, 2, 1), "host > maxHost rejected");
        check(DesktopPluginLogic.checkSpiCompatibility(2, 1, 3, 2, 1), "explicit v2 range ok");

        /* Manifest validation */
        String goodCls = "today.honkai.oronix.desktop.plugin.OronixDesktopFactory";
        check(DesktopPluginLogic.validateManifestMetadata(true, 1, true, 1, 0, goodCls)
            == DesktopPluginStatus.OK, "valid manifest metadata");
        check(DesktopPluginLogic.validateManifestMetadata(false, 1, true, 1, 0, goodCls)
            == DesktopPluginStatus.BAD_METADATA, "missing SPI_VERSION");
        check(DesktopPluginLogic.validateManifestMetadata(true, 1, false, 1, 0, goodCls)
            == DesktopPluginStatus.BAD_METADATA, "missing MIN_HOST_SPI_VERSION");
        check(DesktopPluginLogic.validateManifestMetadata(true, 1, true, 1, 0, "evil.Cls")
            == DesktopPluginStatus.BAD_METADATA, "bad factory class");
        check(DesktopPluginLogic.validateManifestMetadata(true, 2, true, 1, 0, goodCls)
            == DesktopPluginStatus.SPI_INCOMPATIBLE, "future SPI version -> SPI_INCOMPATIBLE");
        check(DesktopPluginLogic.validateManifestMetadata(true, 1, true, 2, 0, goodCls)
            == DesktopPluginStatus.SPI_INCOMPATIBLE, "minHost > host -> SPI_INCOMPATIBLE");

        /* Descriptor validation */
        DesktopPluginDescriptor okDesc = new DesktopPluginDescriptor(
            DesktopSpiVersion.PLUGIN_PACKAGE, "Oronix Desktop", "0.1.0", 5L, 1, 1, 0, 0L);
        check(DesktopPluginLogic.validateDescriptor(okDesc, DesktopSpiVersion.PLUGIN_PACKAGE, 5L)
            == DesktopPluginStatus.OK, "valid descriptor");
        check(DesktopPluginLogic.validateDescriptor(null, DesktopSpiVersion.PLUGIN_PACKAGE, 5L)
            == DesktopPluginStatus.BAD_METADATA, "null descriptor rejected");
        check(DesktopPluginLogic.validateDescriptor(okDesc, DesktopSpiVersion.PLUGIN_PACKAGE, 6L)
            == DesktopPluginStatus.BAD_METADATA, "versionCode mismatch rejected");
        DesktopPluginDescriptor badId = new DesktopPluginDescriptor(
            "com.other.pkg", "Other", "0.1.0", 5L, 1, 1, 0, 0L);
        check(DesktopPluginLogic.validateDescriptor(badId, DesktopSpiVersion.PLUGIN_PACKAGE, 5L)
            == DesktopPluginStatus.BAD_METADATA, "pluginId mismatch rejected");
        DesktopPluginDescriptor futureSpi = new DesktopPluginDescriptor(
            DesktopSpiVersion.PLUGIN_PACKAGE, "Oronix Desktop", "0.2.0", 5L, 2, 2, 0, 0L);
        check(DesktopPluginLogic.validateDescriptor(futureSpi, DesktopSpiVersion.PLUGIN_PACKAGE, 5L)
            == DesktopPluginStatus.SPI_INCOMPATIBLE, "descriptor SPI mismatch rejected");
    }

    private static void testApkPathAndStatL6() {
        List<String> paths = DesktopPluginLogic.collectNormalizedApkPaths(
            "/data/app/~~abc/today.honkai.oronix.desktop-xyz/base.apk",
            new String[] {
                "/data/app/~~abc/today.honkai.oronix.desktop-xyz/split_b.apk",
                "",
                null,
                "/data/app/~~abc/today.honkai.oronix.desktop-xyz/base.apk",
                "/data/app/~~abc/today.honkai.oronix.desktop-xyz/split_a.apk",
                "/data/app/~~abc/today.honkai.oronix.desktop-xyz/split_b.apk"
            });
        check(paths.size() == 3, "splits deduplicated with base");
        check(paths.get(0).endsWith("base.apk"), "sourceDir stays first");
        check(paths.get(1).endsWith("split_a.apk"), "splits sorted lexicographically (0)");
        check(paths.get(2).endsWith("split_b.apk"), "splits sorted lexicographically (1)");
        check(DesktopPluginLogic.collectNormalizedApkPaths("", null).isEmpty(), "empty sourceDir -> empty list");

        String base = "/data/app/~~rand/today.honkai.oronix.desktop-rand/base.apk";
        check(DesktopPluginLogic.isAllowedApkPath(base, base), "/data/app allowed");
        check(DesktopPluginLogic.isAllowedApkPath("/system/priv-app/OronixDesktop/base.apk",
            "/system/priv-app/OronixDesktop/base.apk"), "/system allowed");
        check(DesktopPluginLogic.isAllowedApkPath("/product/app/OronixDesktop/base.apk",
            "/product/app/OronixDesktop/base.apk"), "/product allowed");
        check(DesktopPluginLogic.isAllowedApkPath("/system_ext/app/OronixDesktop/base.apk",
            "/system_ext/app/OronixDesktop/base.apk"), "/system_ext allowed");

        check(!DesktopPluginLogic.isAllowedApkPath(base, "/sdcard/evil.apk"), "canonical mismatch rejected");
        check(!DesktopPluginLogic.isAllowedApkPath("/sdcard/base.apk", "/sdcard/base.apk"), "/sdcard rejected");
        check(!DesktopPluginLogic.isAllowedApkPath("/storage/emulated/0/base.apk",
            "/storage/emulated/0/base.apk"), "/storage rejected");
        check(!DesktopPluginLogic.isAllowedApkPath("/data/local/tmp/base.apk",
            "/data/local/tmp/base.apk"), "/data/local/tmp rejected");
        check(!DesktopPluginLogic.isAllowedApkPath("/data/user/0/today.honkai.oronix/files/base.apk",
            "/data/user/0/today.honkai.oronix/files/base.apk"), "host private dir rejected");
        check(!DesktopPluginLogic.isAllowedApkPath("/data/app/../local/tmp/base.apk",
            "/data/app/../local/tmp/base.apk"), ".. traversal rejected");
        check(!DesktopPluginLogic.isAllowedApkPath("/data/app/foo/base.dex",
            "/data/app/foo/base.dex"), "non-apk extension rejected");
        check(!DesktopPluginLogic.isAllowedApkPath("/data/app/foo/base.apk\0",
            "/data/app/foo/base.apk\0"), "NUL byte rejected");

        check(DesktopPluginLogic.validateApkFileStat(true, false, 1000, 0100644, false)
            == DesktopPluginStatus.OK, "system uid 1000 mode 0644 ro ok");
        check(DesktopPluginLogic.validateApkFileStat(true, false, 0, 0100444, false)
            == DesktopPluginStatus.OK, "root uid 0 mode 0444 ro ok");
        check(DesktopPluginLogic.validateApkFileStat(true, true, 1000, 0120644, false)
            == DesktopPluginStatus.PATH_UNSAFE, "symlink rejected");
        check(DesktopPluginLogic.validateApkFileStat(false, false, 1000, 0040755, false)
            == DesktopPluginStatus.PATH_UNSAFE, "directory rejected");
        check(DesktopPluginLogic.validateApkFileStat(true, false, 10123, 0100644, false)
            == DesktopPluginStatus.PATH_UNSAFE, "app uid owner rejected");
        check(DesktopPluginLogic.validateApkFileStat(true, false, 1000, 0100664, false)
            == DesktopPluginStatus.WRITABLE_DEX, "group-writable rejected");
        check(DesktopPluginLogic.validateApkFileStat(true, false, 1000, 0100646, false)
            == DesktopPluginStatus.WRITABLE_DEX, "world-writable rejected");
        check(DesktopPluginLogic.validateApkFileStat(true, false, 1000, 0100644, true)
            == DesktopPluginStatus.WRITABLE_DEX, "canWrite() true rejected");
    }

    private static void testZipAuditAndSizeL7() {
        check(DesktopPluginLogic.isApkSizeAllowed(1L), "1 byte allowed");
        check(DesktopPluginLogic.isApkSizeAllowed(DesktopPluginLogic.MAX_PLUGIN_APK_BYTES), "16 MiB allowed");
        check(!DesktopPluginLogic.isApkSizeAllowed(DesktopPluginLogic.MAX_PLUGIN_APK_BYTES + 1L), "16 MiB + 1 rejected");
        check(!DesktopPluginLogic.isApkSizeAllowed(0L), "0 bytes rejected");
        check(!DesktopPluginLogic.isApkSizeAllowed(-1L), "negative size rejected");

        check(DesktopPluginLogic.isForbiddenNativeZipEntry("lib/arm64-v8a/libevil.so"), "lib/*.so forbidden");
        check(DesktopPluginLogic.isForbiddenNativeZipEntry("LIB/armeabi-v7a/foo"), "LIB/* forbidden");
        check(DesktopPluginLogic.isForbiddenNativeZipEntry("assets/hidden.SO"), "*.SO forbidden");
        check(DesktopPluginLogic.isForbiddenNativeZipEntry("res/raw/foo.so/bar"), ".so/ subdir forbidden");
        check(DesktopPluginLogic.isForbiddenNativeZipEntry("/etc/passwd"), "absolute zip entry forbidden");
        check(DesktopPluginLogic.isForbiddenNativeZipEntry("../classes.dex"), "zip traversal forbidden");
        check(!DesktopPluginLogic.isForbiddenNativeZipEntry("classes.dex"), "classes.dex allowed");
        check(!DesktopPluginLogic.isForbiddenNativeZipEntry("assets/library.json"), "assets/library.json allowed");

        check(DesktopPluginLogic.isDexZipEntry("classes.dex"), "classes.dex is dex");
        check(DesktopPluginLogic.isDexZipEntry("classes2.dex"), "classes2.dex is dex");
        check(DesktopPluginLogic.isDexZipEntry("classes12.dex"), "classes12.dex is dex");
        check(!DesktopPluginLogic.isDexZipEntry("classes0.dex"), "classes0.dex not valid dex");
        check(!DesktopPluginLogic.isDexZipEntry("classes1.dex"), "classes1.dex not valid dex");
        check(!DesktopPluginLogic.isDexZipEntry("classes02.dex"), "leading zero classes02.dex rejected");
        check(!DesktopPluginLogic.isDexZipEntry("assets/classes.dex"), "nested classes.dex not root dex");

        ZipAuditResult okDex = DesktopPluginLogic.auditZipEntries(120_000L,
            Arrays.asList("AndroidManifest.xml", "resources.arsc", "classes.dex", "classes2.dex"));
        check(okDex.isOk() && okDex.hasDex, "clean APK passes with hasDex=true");

        ZipAuditResult resOnly = DesktopPluginLogic.auditZipEntries(50_000L,
            Arrays.asList("AndroidManifest.xml", "resources.arsc", "res/values/strings.xml"));
        check(resOnly.isOk() && !resOnly.hasDex, "resource-only split passes with hasDex=false");

        ZipAuditResult hasSo = DesktopPluginLogic.auditZipEntries(120_000L,
            Arrays.asList("AndroidManifest.xml", "classes.dex", "lib/arm64-v8a/libfoo.so"));
        check(hasSo.status == DesktopPluginStatus.NATIVE_LIB_FORBIDDEN, "APK with .so fails");

        ZipAuditResult tooBig = DesktopPluginLogic.auditZipEntries(
            DesktopPluginLogic.MAX_PLUGIN_APK_BYTES + 1L, Collections.singletonList("classes.dex"));
        check(tooBig.status == DesktopPluginStatus.APK_TOO_LARGE, "oversized APK fails");
    }

    private static void testCircuitBreakerStateMachineL8() {
        String fp1 = DesktopPluginLogic.buildFingerprint(1L, "AABBCC");
        String fp2 = DesktopPluginLogic.buildFingerprint(2L, "112233");
        check("1:aabbcc".equals(fp1), "fingerprint lowercases sha256");
        check("".equals(DesktopPluginLogic.buildFingerprint(-1L, "aa")), "negative version -> empty fp");
        check("".equals(DesktopPluginLogic.buildFingerprint(1L, "   ")), "blank sha -> empty fp");

        /* Normal clean load */
        BreakerDecision d1 = DesktopPluginLogic.evaluateBeforeLoad(BreakerState.EMPTY, fp1);
        check(d1.allowed && !d1.justTripped && fp1.equals(d1.nextState.pendingFp),
            "fresh load allowed with pendingFp set");
        BreakerState afterOk = DesktopPluginLogic.onLoadFinished(d1.nextState, fp1, true, "");
        check(afterOk.pendingFp.isEmpty() && afterOk.blockedFp.isEmpty(),
            "successful load clears pending and blocked");

        /* Simulated native SIGBUS/crash leaves pendingFp == fp1 */
        BreakerDecision dCrash = DesktopPluginLogic.evaluateBeforeLoad(d1.nextState, fp1);
        check(!dCrash.allowed && dCrash.justTripped && DesktopPluginLogic.ERR_CRASH.equals(dCrash.blockedError)
            && fp1.equals(dCrash.nextState.blockedFp) && dCrash.nextState.pendingFp.isEmpty(),
            "leftover pendingFp trips circuit breaker on next attempt");

        /* Subsequent retry on same blocked fp1 stays blocked without re-tripping */
        BreakerDecision dBlocked = DesktopPluginLogic.evaluateBeforeLoad(dCrash.nextState, fp1);
        check(!dBlocked.allowed && !dBlocked.justTripped && DesktopPluginLogic.ERR_CRASH.equals(dBlocked.blockedError),
            "same fp remains blocked");
        check(DesktopPluginLogic.ERR_CRASH.equals(
            DesktopPluginLogic.blockedErrorForFingerprint(dCrash.nextState, fp1)),
            "blockedErrorForFingerprint reports crash");

        /* Upgrading to fp2 automatically unblocks! */
        BreakerDecision dUpgrade = DesktopPluginLogic.evaluateBeforeLoad(dCrash.nextState, fp2);
        check(dUpgrade.allowed && !dUpgrade.justTripped
            && fp2.equals(dUpgrade.nextState.pendingFp) && dUpgrade.nextState.blockedFp.isEmpty(),
            "new version fp2 auto-unblocks stale fp1");
        check("".equals(DesktopPluginLogic.blockedErrorForFingerprint(dCrash.nextState, fp2)),
            "blockedErrorForFingerprint empty for upgraded fp2");

        /* Load failure blocks fp2 */
        BreakerState afterFail = DesktopPluginLogic.onLoadFinished(
            dUpgrade.nextState, fp2, false, "VerifyError: bad bytecode");
        check(fp2.equals(afterFail.blockedFp) && afterFail.pendingFp.isEmpty()
            && afterFail.blockedErr.contains("VerifyError"), "load failure blocks fp2");

        /* Runtime faults: 1st RuntimeException does not trip, 2nd within 60s trips */
        BreakerState live = DesktopPluginLogic.onLoadFinished(dUpgrade.nextState, fp2, true, "");
        BreakerDecision rf1 = DesktopPluginLogic.onRuntimeFault(live, fp2, false, "NPE 1", 10_000L);
        check(rf1.allowed && !rf1.justTripped && rf1.nextState.runtimeFailCount == 1
            && rf1.nextState.blockedFp.isEmpty(), "1st RuntimeException does not permanently block");

        /* Fault AFTER 60s window expires resets count back to 1 instead of tripping */
        BreakerDecision rfExpired = DesktopPluginLogic.onRuntimeFault(
            rf1.nextState, fp2, false, "NPE later", 10_000L + DesktopPluginLogic.RUNTIME_FAULT_WINDOW_MS + 1L);
        check(rfExpired.allowed && !rfExpired.justTripped && rfExpired.nextState.runtimeFailCount == 1
            && rfExpired.nextState.blockedFp.isEmpty(), "expired window resets RuntimeException counter");

        /* 2nd RuntimeException within 60s trips breaker */
        BreakerDecision rf2 = DesktopPluginLogic.onRuntimeFault(
            rfExpired.nextState, fp2, false, "NPE 2", 10_000L + DesktopPluginLogic.RUNTIME_FAULT_WINDOW_MS + 5_000L);
        check(!rf2.allowed && rf2.justTripped && fp2.equals(rf2.nextState.blockedFp),
            "2nd RuntimeException within 60s trips breaker");

        /* Fatal Error (LinkageError / OOM) trips immediately on 1st occurrence */
        BreakerDecision rfFatal = DesktopPluginLogic.onRuntimeFault(
            live, fp2, true, "NoSuchMethodError", 50_000L);
        check(!rfFatal.allowed && rfFatal.justTripped && fp2.equals(rfFatal.nextState.blockedFp),
            "single fatal Error trips breaker immediately");
    }

    private static void testIsolatedPrefsValidation() {
        check(DesktopPluginLogic.isValidPluginPrefKey("a"), "1-char key valid");
        check(DesktopPluginLogic.isValidPluginPrefKey("dock.position_v1-main"), "alnum._- key valid");
        StringBuilder k64 = new StringBuilder();
        for (int i = 0; i < 64; i++) k64.append('k');
        check(DesktopPluginLogic.isValidPluginPrefKey(k64.toString()), "64-char key valid");
        check(!DesktopPluginLogic.isValidPluginPrefKey(k64 + "x"), "65-char key rejected");
        check(!DesktopPluginLogic.isValidPluginPrefKey(""), "empty key rejected");
        check(!DesktopPluginLogic.isValidPluginPrefKey(null), "null key rejected");
        check(!DesktopPluginLogic.isValidPluginPrefKey("bad/key"), "slash key rejected");
        check(!DesktopPluginLogic.isValidPluginPrefKey("bad key"), "space key rejected");
        check(!DesktopPluginLogic.isValidPluginPrefKey("bad:key"), "colon key rejected");

        byte[] exact16k = new byte[DesktopSpiVersion.MAX_PREF_VALUE_BYTES];
        Arrays.fill(exact16k, (byte) 'a');
        String val16k = new String(exact16k, StandardCharsets.UTF_8);
        check(DesktopPluginLogic.isValidPluginPrefValue(val16k), "exact 16 KiB value allowed");
        check(!DesktopPluginLogic.isValidPluginPrefValue(val16k + "b"), "16 KiB + 1 byte rejected");
        /* Multi-byte UTF-8 boundary check: 5462 * 3 = 16386 > 16384 bytes */
        StringBuilder utf8Over = new StringBuilder();
        for (int i = 0; i < 5462; i++) utf8Over.append('\u4e2d');
        check(!DesktopPluginLogic.isValidPluginPrefValue(utf8Over.toString()),
            "multi-byte UTF-8 > 16 KiB rejected");
        check(!DesktopPluginLogic.isValidPluginPrefValue(null), "null value rejected");

        check(DesktopPluginLogic.canPutPluginPref("k", "v", 255, false), "256th new key allowed");
        check(!DesktopPluginLogic.canPutPluginPref("k", "v", 256, false), "257th new key rejected");
        check(DesktopPluginLogic.canPutPluginPref("k", "v", 256, true), "updating existing key at cap allowed");
    }

    public static void main(String[] args) {
        testPackagePolicyL4();
        testManifestMetadataAndSpiNegotiationL5();
        testApkPathAndStatL6();
        testZipAuditAndSizeL7();
        testCircuitBreakerStateMachineL8();
        testIsolatedPrefsValidation();
        System.out.println("DesktopPluginLogicTest: " + passed + " checks passed");
    }
}
