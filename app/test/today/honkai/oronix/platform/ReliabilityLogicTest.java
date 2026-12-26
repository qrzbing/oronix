package today.honkai.oronix.platform;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

public final class ReliabilityLogicTest {
    private static int passed = 0;
    private static final long MIB = 1024L * 1024L;
    private static final long GIB = 1024L * MIB;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    private static void checkEq(Object expected, Object actual, String msg) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError("FAIL: " + msg + " (expected=" + expected + ", actual=" + actual + ")");
        }
        passed++;
    }

    private static void testUserStoppedAndInteractiveShell() {
        ReliabilityLogic.Diagnosis d1 = ReliabilityLogic.diagnoseSigkill(
            ReliabilityLogic.KillContext.builder()
                .userInitiated(true)
                .currentChildProcs(32)
                .amLowMemory(true)
                .build());
        checkEq(ReliabilityLogic.Verdict.USER_STOPPED, d1.verdict, "userInitiated -> USER_STOPPED");
        checkEq(ReliabilityLogic.Confidence.HIGH, d1.confidence, "userInitiated -> HIGH");
        check(!d1.showPhantomFix && !d1.showBatteryOptFix && !d1.showOomTips, "userInitiated hides all action flags");

        /* Interactive shell where inner command was SIGKILL'd (rc=137) but login shell exited normally (!wasSignaled) */
        ReliabilityLogic.Diagnosis d2 = ReliabilityLogic.diagnoseSigkill(
            ReliabilityLogic.KillContext.builder()
                .interactiveShell(true)
                .wasSignaled(false)
                .exitCode(137)
                .currentChildProcs(31)
                .build());
        checkEq(ReliabilityLogic.Verdict.USER_STOPPED, d2.verdict, "interactive shell non-signaled 137 -> USER_STOPPED");
        checkEq(ReliabilityLogic.Confidence.MEDIUM, d2.confidence, "interactive shell non-signaled 137 -> MEDIUM");

        /* Interactive shell itself SIGKILL'd (wasSignaled=true) must still be diagnosed */
        ReliabilityLogic.Diagnosis d3 = ReliabilityLogic.diagnoseSigkill(
            ReliabilityLogic.KillContext.builder()
                .sdkInt(34)
                .interactiveShell(true)
                .wasSignaled(true)
                .exitCode(137)
                .peakChildProcsRecent(30)
                .availMemBytes(3L * GIB)
                .totalMemBytes(8L * GIB)
                .lowMemThresholdBytes(200L * MIB)
                .phantomMonitorSetting(ReliabilityLogic.PHANTOM_SETTING_ENABLED_OR_DEFAULT)
                .build());
        checkEq(ReliabilityLogic.Verdict.PHANTOM_PROCESS_LIKELY, d3.verdict, "signaled interactive shell diagnosed as phantom");
        checkEq(ReliabilityLogic.Confidence.HIGH, d3.confidence, "high confidence phantom");
    }

    private static void testOomTextAndScoringMatrix() {
        check(ReliabilityLogic.hasOomText("Fatal error: Out of Memory while compiling"), "OOM text case-insensitive");
        check(ReliabilityLogic.hasOomText("mmap failed: Cannot allocate memory"), "cannot allocate memory");
        check(ReliabilityLogic.hasOomText("terminate called after throwing an instance of 'std::bad_alloc'"), "std::bad_alloc");
        check(ReliabilityLogic.hasOomText("memory allocation of 1073741824 bytes failed"), "rust memory allocation of");
        check(ReliabilityLogic.hasOomText("\u001b[31mInvoked oom-killer\u001b[0m"), "ANSI-wrapped oom-killer");
        check(!ReliabilityLogic.hasOomText("Killed"), "bare Killed must NOT match OOM text");
        check(!ReliabilityLogic.hasOomText("sh: line 1: 1234 Killed"), "shell Killed line must NOT match OOM text");
        check(!ReliabilityLogic.hasOomText(null) && !ReliabilityLogic.hasOomText(""), "null/empty OOM text false");

        /* OOM text (+4) beats phantom (+2) */
        ReliabilityLogic.Diagnosis oomText = ReliabilityLogic.diagnoseSigkill(
            ReliabilityLogic.KillContext.builder()
                .sdkInt(34)
                .peakChildProcsRecent(18)
                .availMemBytes(2L * GIB)
                .totalMemBytes(8L * GIB)
                .lowMemThresholdBytes(200L * MIB)
                .outputTail("error: std::bad_alloc")
                .build());
        checkEq(ReliabilityLogic.Verdict.OOM_LMKD_LIKELY, oomText.verdict, "OOM text (+4) beats phantom (+2)");
        checkEq(ReliabilityLogic.Confidence.HIGH, oomText.confidence, "oomScore 4 -> HIGH");
        check(oomText.showOomTips && oomText.showPhantomFix && oomText.showBatteryOptFix, "action flags decoupled");

        /* amLowMemory (+3) with no phantom -> OOM MEDIUM */
        ReliabilityLogic.Diagnosis amLow = ReliabilityLogic.diagnoseSigkill(
            ReliabilityLogic.KillContext.builder()
                .sdkInt(34)
                .amLowMemory(true)
                .availMemBytes(1L * GIB)
                .totalMemBytes(8L * GIB)
                .lowMemThresholdBytes(200L * MIB)
                .currentChildProcs(4)
                .batteryOptIgnored(true)
                .build());
        checkEq(ReliabilityLogic.Verdict.OOM_LMKD_LIKELY, amLow.verdict, "amLowMemory -> OOM");
        checkEq(ReliabilityLogic.Confidence.MEDIUM, amLow.confidence, "oomScore 3 -> MEDIUM");
        check(!amLow.showBatteryOptFix, "battery ignored hides battery fix");

        /* recentTrimCritical (+3) + avail <= lowMemThreshold (+3) -> score 6 -> OOM HIGH even with 30 procs (+4) */
        ReliabilityLogic.Diagnosis trimPlusLow = ReliabilityLogic.diagnoseSigkill(
            ReliabilityLogic.KillContext.builder()
                .sdkInt(34)
                .recentTrimCritical(true)
                .availMemBytes(150L * MIB)
                .minAvailMemRecentBytes(120L * MIB)
                .lowMemThresholdBytes(200L * MIB)
                .totalMemBytes(8L * GIB)
                .peakChildProcsRecent(30)
                .build());
        checkEq(ReliabilityLogic.Verdict.OOM_LMKD_LIKELY, trimPlusLow.verdict, "oomScore 6 > phantomScore 4 -> OOM");
        checkEq(ReliabilityLogic.Confidence.HIGH, trimPlusLow.confidence, "oomScore 6 -> HIGH");
        checkEq(120L * MIB, trimPlusLow.effAvailBytes, "effAvail picks min positive");

        /* effAvail <= 1.5x lowMemThreshold (+2) with 0 phantom -> OOM MEDIUM */
        ReliabilityLogic.Diagnosis nearThresh = ReliabilityLogic.diagnoseSigkill(
            ReliabilityLogic.KillContext.builder()
                .sdkInt(34)
                .availMemBytes(280L * MIB)
                .lowMemThresholdBytes(200L * MIB)
                .totalMemBytes(8L * GIB)
                .currentChildProcs(3)
                .build());
        checkEq(ReliabilityLogic.Verdict.OOM_LMKD_LIKELY, nearThresh.verdict, "1.5x threshold -> OOM MEDIUM");
        checkEq(ReliabilityLogic.Confidence.MEDIUM, nearThresh.confidence, "oomScore 2 -> MEDIUM");

        /* effAvail < 256 MiB (+2) when threshold unknown */
        ReliabilityLogic.Diagnosis sub256 = ReliabilityLogic.diagnoseSigkill(
            ReliabilityLogic.KillContext.builder()
                .sdkInt(34)
                .availMemBytes(200L * MIB)
                .totalMemBytes(8L * GIB)
                .currentChildProcs(5)
                .build());
        checkEq(ReliabilityLogic.Verdict.OOM_LMKD_LIKELY, sub256.verdict, "<256 MiB -> OOM MEDIUM");

        /* availPct < 7% (+2) on a 12 GiB phone even if > 256 MiB (e.g. 600 MiB = 4.88%) */
        ReliabilityLogic.Diagnosis lowPct = ReliabilityLogic.diagnoseSigkill(
            ReliabilityLogic.KillContext.builder()
                .sdkInt(34)
                .availMemBytes(600L * MIB)
                .totalMemBytes(12L * GIB)
                .currentChildProcs(2)
                .build());
        checkEq(ReliabilityLogic.Verdict.OOM_LMKD_LIKELY, lowPct.verdict, "<7% avail -> OOM MEDIUM");

        /* effAvail < 512 MiB (+1) alone -> SIGKILL_UNKNOWN (LOW), but showOomTips=true */
        ReliabilityLogic.Diagnosis mildLow = ReliabilityLogic.diagnoseSigkill(
            ReliabilityLogic.KillContext.builder()
                .sdkInt(34)
                .availMemBytes(400L * MIB)
                .totalMemBytes(4L * GIB)
                .lowMemThresholdBytes(100L * MIB)
                .currentChildProcs(5)
                .build());
        checkEq(ReliabilityLogic.Verdict.SIGKILL_UNKNOWN, mildLow.verdict, "oomScore 1 -> SIGKILL_UNKNOWN");
        checkEq(ReliabilityLogic.Confidence.LOW, mildLow.confidence, "oomScore 1 -> LOW");
        check(mildLow.showOomTips, "oomScore 1 sets showOomTips");
    }

    private static void testPhantomScoringAndApiGating() {
        /* API 30: phantomScore forced 0, showPhantomFix=false */
        ReliabilityLogic.Diagnosis api30 = ReliabilityLogic.diagnoseSigkill(
            ReliabilityLogic.KillContext.builder()
                .sdkInt(30)
                .peakChildProcsRecent(32)
                .availMemBytes(3L * GIB)
                .totalMemBytes(8L * GIB)
                .build());
        checkEq(ReliabilityLogic.Verdict.SIGKILL_UNKNOWN, api30.verdict, "API 30 ignores phantom cap");
        check(!api30.showPhantomFix && !api30.useLegacyApi31Adb, "API 30 hides phantom fix");

        /* API 31: phantom active + useLegacyApi31Adb=true */
        ReliabilityLogic.Diagnosis api31 = ReliabilityLogic.diagnoseSigkill(
            ReliabilityLogic.KillContext.builder()
                .sdkInt(31)
                .peakChildProcsRecent(29)
                .availMemBytes(3L * GIB)
                .totalMemBytes(8L * GIB)
                .phantomMonitorSetting(ReliabilityLogic.PHANTOM_SETTING_UNKNOWN)
                .build());
        checkEq(ReliabilityLogic.Verdict.PHANTOM_PROCESS_LIKELY, api31.verdict, "API 31 peak 29 -> phantom");
        checkEq(ReliabilityLogic.Confidence.HIGH, api31.confidence, "API 31 phantom HIGH");
        check(api31.showPhantomFix && api31.useLegacyApi31Adb, "API 31 sets legacy ADB flag");

        /* API 34 with phantom monitor disabled -> phantomScore=0, showPhantomFix=false */
        ReliabilityLogic.Diagnosis disabled = ReliabilityLogic.diagnoseSigkill(
            ReliabilityLogic.KillContext.builder()
                .sdkInt(34)
                .peakChildProcsRecent(32)
                .availMemBytes(3L * GIB)
                .totalMemBytes(8L * GIB)
                .phantomMonitorSetting(ReliabilityLogic.PHANTOM_SETTING_DISABLED)
                .build());
        checkEq(ReliabilityLogic.Verdict.SIGKILL_UNKNOWN, disabled.verdict, "disabled monitor -> not phantom");
        check(!disabled.showPhantomFix, "disabled monitor hides phantom fix");

        /* peakProcs >= 28 with oomScore 1 -> PHANTOM MEDIUM */
        ReliabilityLogic.Diagnosis phantomWithMildMem = ReliabilityLogic.diagnoseSigkill(
            ReliabilityLogic.KillContext.builder()
                .sdkInt(34)
                .peakChildProcsRecent(28)
                .availMemBytes(450L * MIB)
                .totalMemBytes(4L * GIB)
                .lowMemThresholdBytes(100L * MIB)
                .phantomMonitorSetting(ReliabilityLogic.PHANTOM_SETTING_ENABLED_OR_DEFAULT)
                .build());
        checkEq(ReliabilityLogic.Verdict.PHANTOM_PROCESS_LIKELY, phantomWithMildMem.verdict, "phantom 4 > oom 1");
        checkEq(ReliabilityLogic.Confidence.MEDIUM, phantomWithMildMem.confidence, "oomScore > 0 lowers phantom to MEDIUM");
        check(phantomWithMildMem.showOomTips && phantomWithMildMem.showPhantomFix, "both tips shown");

        /* peakProcs 16..27 with oomScore 0 -> PHANTOM MEDIUM */
        ReliabilityLogic.Diagnosis midProcs = ReliabilityLogic.diagnoseSigkill(
            ReliabilityLogic.KillContext.builder()
                .sdkInt(34)
                .currentChildProcs(16)
                .availMemBytes(3L * GIB)
                .totalMemBytes(8L * GIB)
                .build());
        checkEq(ReliabilityLogic.Verdict.PHANTOM_PROCESS_LIKELY, midProcs.verdict, "16 procs -> phantom MEDIUM");
        checkEq(ReliabilityLogic.Confidence.MEDIUM, midProcs.confidence, "16 procs -> MEDIUM");

        /* appInBackground && peakProcs >= 8 -> PHANTOM MEDIUM */
        ReliabilityLogic.Diagnosis bgProcs = ReliabilityLogic.diagnoseSigkill(
            ReliabilityLogic.KillContext.builder()
                .sdkInt(34)
                .appInBackground(true)
                .peakChildProcsRecent(9)
                .availMemBytes(3L * GIB)
                .totalMemBytes(8L * GIB)
                .build());
        checkEq(ReliabilityLogic.Verdict.PHANTOM_PROCESS_LIKELY, bgProcs.verdict, "bg + 9 procs -> phantom MEDIUM");

        /* Foreground peakProcs=13 with oomScore=0 -> phantomScore=1 -> SIGKILL_UNKNOWN */
        ReliabilityLogic.Diagnosis mildProcs = ReliabilityLogic.diagnoseSigkill(
            ReliabilityLogic.KillContext.builder()
                .sdkInt(34)
                .appInBackground(false)
                .peakChildProcsRecent(13)
                .availMemBytes(3L * GIB)
                .totalMemBytes(8L * GIB)
                .build());
        checkEq(ReliabilityLogic.Verdict.SIGKILL_UNKNOWN, mildProcs.verdict, "fg 13 procs -> phantomScore 1 -> UNKNOWN");

        /* Tie case: oomScore 4 vs phantomScore 4 -> SIGKILL_UNKNOWN (LOW), both flags enabled */
        ReliabilityLogic.Diagnosis tie = ReliabilityLogic.diagnoseSigkill(
            ReliabilityLogic.KillContext.builder()
                .sdkInt(34)
                .peakChildProcsRecent(31)
                .outputTail("Out of memory")
                .availMemBytes(3L * GIB)
                .totalMemBytes(8L * GIB)
                .build());
        checkEq(ReliabilityLogic.Verdict.SIGKILL_UNKNOWN, tie.verdict, "4 vs 4 tie -> UNKNOWN");
        checkEq(ReliabilityLogic.Confidence.LOW, tie.confidence, "4 vs 4 tie -> LOW");
        check(tie.showPhantomFix && tie.showOomTips, "tie still surfaces both fixes");
    }

    private static void testResolvePhantomMonitorSettingAndCapEnforcement() {
        checkEq("settings_enable_monitor_phantom_procs", ReliabilityLogic.PHANTOM_SETTING_KEY, "global key");
        checkEq("persist.sys.fflag.override.settings_enable_monitor_phantom_procs",
            ReliabilityLogic.PHANTOM_FFLAG_PROP_KEY, "persist fflag prop key");

        /* API < 32: always UNKNOWN regardless of inputs */
        checkEq(ReliabilityLogic.PHANTOM_SETTING_UNKNOWN,
            ReliabilityLogic.resolvePhantomMonitorSetting(30, "false", "false"), "API 30 -> UNKNOWN");
        checkEq(ReliabilityLogic.PHANTOM_SETTING_UNKNOWN,
            ReliabilityLogic.resolvePhantomMonitorSetting(31, "false", "false"), "API 31 -> UNKNOWN");

        /* Android 14+ Developer Options toggle writes persist.sys.fflag.override.*=false while Settings.Global is null */
        checkEq(ReliabilityLogic.PHANTOM_SETTING_DISABLED,
            ReliabilityLogic.resolvePhantomMonitorSetting(34, null, "false"), "API 34 null global + false prop -> DISABLED");
        checkEq(ReliabilityLogic.PHANTOM_SETTING_DISABLED,
            ReliabilityLogic.resolvePhantomMonitorSetting(35, "", " FALSE "), "API 35 empty global + FALSE prop -> DISABLED");
        checkEq(ReliabilityLogic.PHANTOM_SETTING_DISABLED,
            ReliabilityLogic.resolvePhantomMonitorSetting(34, "  ", "0"), "API 34 blank global + 0 prop -> DISABLED");

        /* Developer Options disabled resets persist prop to true; unset defaults to enabled */
        checkEq(ReliabilityLogic.PHANTOM_SETTING_ENABLED_OR_DEFAULT,
            ReliabilityLogic.resolvePhantomMonitorSetting(34, null, "true"), "API 34 null global + true prop -> ENABLED");
        checkEq(ReliabilityLogic.PHANTOM_SETTING_ENABLED_OR_DEFAULT,
            ReliabilityLogic.resolvePhantomMonitorSetting(34, null, ""), "API 34 unset global + empty prop -> ENABLED");
        checkEq(ReliabilityLogic.PHANTOM_SETTING_ENABLED_OR_DEFAULT,
            ReliabilityLogic.resolvePhantomMonitorSetting(34, null, null), "API 34 both null -> ENABLED");

        /* Strict AOSP FeatureFlagUtils.isEnabled() precedence: non-empty Settings.Global wins over persist prop */
        checkEq(ReliabilityLogic.PHANTOM_SETTING_ENABLED_OR_DEFAULT,
            ReliabilityLogic.resolvePhantomMonitorSetting(34, "true", "false"),
            "global=true overrides persist prop=false (AOSP precedence)");
        checkEq(ReliabilityLogic.PHANTOM_SETTING_DISABLED,
            ReliabilityLogic.resolvePhantomMonitorSetting(34, "false", "true"),
            "global=false overrides persist prop=true (AOSP precedence)");
        checkEq(ReliabilityLogic.PHANTOM_SETTING_DISABLED,
            ReliabilityLogic.resolvePhantomMonitorSetting(32, "0", "true"),
            "API 32 global=0 overrides persist prop=true");

        /* Cap enforcement predicate for UI badge / subtitle / diagnostics */
        check(!ReliabilityLogic.isPhantomCapEnforced(30, ReliabilityLogic.PHANTOM_SETTING_UNKNOWN),
            "API 30 has no 32-proc phantom cap");
        check(ReliabilityLogic.isPhantomCapEnforced(31, ReliabilityLogic.PHANTOM_SETTING_UNKNOWN),
            "API 31 enforces cap when unknown");
        check(!ReliabilityLogic.isPhantomCapEnforced(34, ReliabilityLogic.PHANTOM_SETTING_DISABLED),
            "API 34 disabled -> cap not enforced");
        check(ReliabilityLogic.isPhantomCapEnforced(34, ReliabilityLogic.PHANTOM_SETTING_ENABLED_OR_DEFAULT),
            "API 34 enabled -> cap enforced");
        check(ReliabilityLogic.isPhantomCapEnforced(34, ReliabilityLogic.PHANTOM_SETTING_UNKNOWN),
            "API 34 unknown -> cap conservatively enforced");
    }

    private static void testParseMemInfoKb() {
        String sample =
            "MemTotal:        7864320 kB\n"
            + "MemFree:          412340 kB\n"
            + "MemAvailable:    2097152 kB\n"
            + "Buffers:           50000 kB\n"
            + "Cached:          1000000 kB\n"
            + "SwapTotal:       4194304 kB\n"
            + "SwapFree:        3145728 kB\n";
        ReliabilityLogic.MemInfo mi = ReliabilityLogic.parseMemInfoKb(sample);
        checkEq(7864320L, mi.memTotalKb, "MemTotal kB");
        checkEq(2097152L, mi.memAvailableKb, "MemAvailable kB");
        checkEq(412340L, mi.memFreeKb, "MemFree kB");
        checkEq(2097152L * 1024L, mi.availableBytes(), "availableBytes from MemAvailable");
        checkEq(7864320L * 1024L, mi.totalBytes(), "totalBytes");

        /* Fallback when MemAvailable missing */
        String oldKernel = "MemTotal: 4000000 kB\nMemFree: 100000 kB\nBuffers: 20000 kB\nCached: 80000 kB\n";
        ReliabilityLogic.MemInfo mi2 = ReliabilityLogic.parseMemInfoKb(oldKernel);
        checkEq(200000L * 1024L, mi2.availableBytes(), "fallback free+buffers+cached");

        ReliabilityLogic.MemInfo empty = ReliabilityLogic.parseMemInfoKb("garbage\nno_colon\nMemTotal: abc\n");
        checkEq(-1L, empty.totalBytes(), "malformed meminfo returns -1");
        checkEq(-1L, empty.availableBytes(), "malformed meminfo avail returns -1");
    }

    private static void testParseNixGcSummary() {
        ReliabilityLogic.NixGcSummary s0 = ReliabilityLogic.parseNixGcSummary(
            "finding garbage collector roots...\n0 store paths deleted, 0.00 MiB freed\n");
        check(s0.parsed && s0.deletedPaths == 0 && s0.freedBytes == 0L, "0 paths 0.00 MiB");

        ReliabilityLogic.NixGcSummary s1 = ReliabilityLogic.parseNixGcSummary(
            "deleting '/nix/store/abc-foo'\n1 store path deleted, 42.50 MiB freed\n");
        check(s1.parsed && s1.deletedPaths == 1 && s1.freedBytes == Math.round(42.50 * MIB), "singular path MiB");

        ReliabilityLogic.NixGcSummary s2 = ReliabilityLogic.parseNixGcSummary(
            "\u001b[32m123 store paths deleted, 1.50 GiB freed\u001b[0m\n");
        check(s2.parsed && s2.deletedPaths == 123 && s2.freedBytes == Math.round(1.50 * GIB), "ANSI GiB");

        ReliabilityLogic.NixGcSummary s3 = ReliabilityLogic.parseNixGcSummary(
            "5 store paths deleted, 512.00 KiB freed");
        check(s3.parsed && s3.deletedPaths == 5 && s3.freedBytes == 512L * 1024L, "KiB");

        ReliabilityLogic.NixGcSummary s4 = ReliabilityLogic.parseNixGcSummary(
            "2 store paths deleted, 1024 B freed");
        check(s4.parsed && s4.deletedPaths == 2 && s4.freedBytes == 1024L, "B");

        /* Multiple summary lines: picks last */
        ReliabilityLogic.NixGcSummary sMulti = ReliabilityLogic.parseNixGcSummary(
            "1 store path deleted, 1.00 MiB freed\n9 store paths deleted, 10.00 MiB freed\n");
        check(sMulti.parsed && sMulti.deletedPaths == 9 && sMulti.freedBytes == 10L * MIB, "picks last summary");

        ReliabilityLogic.NixGcSummary sNone = ReliabilityLogic.parseNixGcSummary("error: something else");
        check(!sNone.parsed && sNone.freedBytes == -1L, "unmatched summary");
    }

    private static void testBatteryGuideGating() {
        check(!ReliabilityLogic.shouldShowBatteryGuide(true, false, 2, 1, false, false), "ignored -> hide");
        check(!ReliabilityLogic.shouldShowBatteryGuide(false, true, 2, 1, false, false), "dismissed -> hide");
        check(!ReliabilityLogic.shouldShowBatteryGuide(false, false, 0, 0, false, false), "0 instances & 0 running -> hide");
        check(ReliabilityLogic.shouldShowBatteryGuide(false, false, 1, 0, false, false), "1 instance -> show");
        check(ReliabilityLogic.shouldShowBatteryGuide(false, false, 1, 0, true, false), "1 existing guide -> show");
        check(ReliabilityLogic.shouldShowBatteryGuide(false, false, 1, 0, false, true), "1 existing guide (turnip) -> show");
        check(!ReliabilityLogic.shouldShowBatteryGuide(false, false, 2, 0, true, true), "2 existing guides + idle -> cap hides battery guide");
        check(ReliabilityLogic.shouldShowBatteryGuide(false, false, 2, 1, true, true), "2 existing guides + running -> show battery guide");
    }

    private static void testGcReclaimMode() {
        checkEq(ReliabilityLogic.GcMode.NONE, ReliabilityLogic.chooseGcReclaimMode(2, true, true), "nixBusy -> NONE");
        checkEq(ReliabilityLogic.GcMode.NONE, ReliabilityLogic.chooseGcReclaimMode(0, true, true), "nixBusy 0 inst -> NONE");
        checkEq(ReliabilityLogic.GcMode.NONE, ReliabilityLogic.chooseGcReclaimMode(2, false, false), "no store entries -> NONE");
        checkEq(ReliabilityLogic.GcMode.NONE, ReliabilityLogic.chooseGcReclaimMode(0, false, false), "no store entries 0 inst -> NONE");
        checkEq(ReliabilityLogic.GcMode.NIX_GC, ReliabilityLogic.chooseGcReclaimMode(1, true, false), "remaining inst -> NIX_GC");
        checkEq(ReliabilityLogic.GcMode.WIPE_EMPTY_STORE, ReliabilityLogic.chooseGcReclaimMode(0, true, false), "0 remaining inst -> WIPE_EMPTY_STORE");
    }

    private static void testAdbCommandsAndTelemetryAndAppExit() {
        checkEq("", ReliabilityLogic.adbPhantomFixCommand(30), "API 30 empty ADB cmd");
        String cmd31 = ReliabilityLogic.adbPhantomFixCommand(31);
        check(cmd31.contains("device_config") && cmd31.contains("max_phantom_processes"), "API 31 uses device_config");
        String cmd32 = ReliabilityLogic.adbPhantomFixCommand(32);
        check(cmd32.contains("settings put global settings_enable_monitor_phantom_procs false"), "API 32 uses settings put global");
        checkEq(cmd32, ReliabilityLogic.adbPhantomFixCommand(35), "API 35 matches API 32");

        String line = ReliabilityLogic.formatTelemetryLine(
            34, 30, 1024L * MIB, 8L * GIB,
            ReliabilityLogic.PHANTOM_SETTING_ENABLED_OR_DEFAULT,
            true, false, true, true);
        check(line.contains("API 34") && line.contains("procs=30") && line.contains("1024/8192 MiB")
            && line.contains("phantom=on") && line.contains("bg=yes") && line.contains("battery=optimized")
            && line.contains("lowMem=yes") && line.contains("trimCrit=yes"), "telemetry line fields: " + line);

        checkEq(ReliabilityLogic.AppExitHint.OOM,
            ReliabilityLogic.classifyAppExitReason(ReliabilityLogic.EXIT_REASON_LOW_MEMORY, 0), "LOW_MEMORY -> OOM");
        checkEq(ReliabilityLogic.AppExitHint.BATTERY_OR_FREEZER,
            ReliabilityLogic.classifyAppExitReason(ReliabilityLogic.EXIT_REASON_FREEZER, 0), "FREEZER -> BATTERY_OR_FREEZER");
        checkEq(ReliabilityLogic.AppExitHint.BATTERY_OR_FREEZER,
            ReliabilityLogic.classifyAppExitReason(ReliabilityLogic.EXIT_REASON_EXCESSIVE_RESOURCE_USAGE, 0), "EXCESSIVE_RESOURCE -> BATTERY_OR_FREEZER");
        checkEq(ReliabilityLogic.AppExitHint.BATTERY_OR_FREEZER,
            ReliabilityLogic.classifyAppExitReason(ReliabilityLogic.EXIT_REASON_SIGNALED, 9), "SIGNALED 9 -> BATTERY_OR_FREEZER");
        checkEq(ReliabilityLogic.AppExitHint.NONE,
            ReliabilityLogic.classifyAppExitReason(ReliabilityLogic.EXIT_REASON_SIGNALED, 11), "SIGSEGV -> NONE");
        checkEq(ReliabilityLogic.AppExitHint.NONE,
            ReliabilityLogic.classifyAppExitReason(ReliabilityLogic.EXIT_REASON_USER_REQUESTED, 0), "USER_REQUESTED -> NONE");
        checkEq(ReliabilityLogic.AppExitHint.NONE,
            ReliabilityLogic.classifyAppExitReason(ReliabilityLogic.EXIT_REASON_USER_STOPPED, 0), "USER_STOPPED -> NONE");
        checkEq(ReliabilityLogic.AppExitHint.NONE,
            ReliabilityLogic.classifyAppExitReason(ReliabilityLogic.EXIT_REASON_CRASH, 0), "CRASH -> NONE");

        /* 3-arg classifyAppExitReason: Honor/Huawei MagicOS/EMUI iAwareF vs real user actions */
        checkEq(ReliabilityLogic.AppExitHint.OEM_BG_KILL,
            ReliabilityLogic.classifyAppExitReason(
                ReliabilityLogic.EXIT_REASON_USER_REQUESTED, 0,
                "[FORCE STOP] stop today.honkai.oronix due to from pid 3187 (system) iAwareF[SystemManager] 312ms"),
            "iAwareF[SystemManager] -> OEM_BG_KILL");
        checkEq(ReliabilityLogic.AppExitHint.OEM_SWIPE_FORCE_STOP,
            ReliabilityLogic.classifyAppExitReason(
                ReliabilityLogic.EXIT_REASON_USER_REQUESTED, 0,
                "[FORCE STOP] stop today.honkai.oronix due to from pid 3187 (system) iAwareF[SystemManagerSwipeUp] 272ms"),
            "iAwareF[SystemManagerSwipeUp] -> OEM_SWIPE_FORCE_STOP (not OEM_BG_KILL)");
        checkEq(ReliabilityLogic.AppExitHint.OEM_SWIPE_FORCE_STOP,
            ReliabilityLogic.classifyAppExitReason(
                ReliabilityLogic.EXIT_REASON_USER_REQUESTED, 0,
                "IAWAREF[SYSTEMMANAGERSWIPEUP]"),
            "case-insensitive iAwareF[SystemManagerSwipeUp]");
        checkEq(ReliabilityLogic.AppExitHint.OEM_BG_KILL,
            ReliabilityLogic.classifyAppExitReason(
                ReliabilityLogic.EXIT_REASON_USER_REQUESTED, 0,
                "[FORCE STOP] stop today.honkai.oronix due to from pid 3187 (system) iAwareF[PowerGenie] 180ms"),
            "iAwareF[PowerGenie] -> OEM_BG_KILL");
        checkEq(ReliabilityLogic.AppExitHint.OEM_SWIPE_FORCE_STOP,
            ReliabilityLogic.classifyAppExitReason(
                ReliabilityLogic.EXIT_REASON_USER_REQUESTED, 0,
                "[FORCE STOP] stop today.honkai.oronix due to from pid 3187 (system) iAwareF[OneKeyClean] 120ms"),
            "iAwareF[OneKeyClean] -> OEM_SWIPE_FORCE_STOP");
        checkEq(ReliabilityLogic.AppExitHint.NONE,
            ReliabilityLogic.classifyAppExitReason(
                ReliabilityLogic.EXIT_REASON_USER_REQUESTED, 0,
                "[FORCE STOP] stop today.honkai.oronix due to clear data"),
            "clear data -> NONE");
        checkEq(ReliabilityLogic.AppExitHint.NONE,
            ReliabilityLogic.classifyAppExitReason(
                ReliabilityLogic.EXIT_REASON_USER_REQUESTED, 0,
                "[FORCE STOP] stop today.honkai.oronix due to uninstall"),
            "uninstall -> NONE");
        checkEq(ReliabilityLogic.AppExitHint.NONE,
            ReliabilityLogic.classifyAppExitReason(
                ReliabilityLogic.EXIT_REASON_USER_REQUESTED, 0,
                "[FORCE STOP] stop today.honkai.oronix due to package update"),
            "package update -> NONE");
        checkEq(ReliabilityLogic.AppExitHint.NONE,
            ReliabilityLogic.classifyAppExitReason(
                ReliabilityLogic.EXIT_REASON_USER_REQUESTED, 0,
                "[FORCE STOP] stop today.honkai.oronix due to from pid 1234 (com.android.settings)"),
            "generic Settings force stop -> NONE");
        checkEq(ReliabilityLogic.AppExitHint.NONE,
            ReliabilityLogic.classifyAppExitReason(
                ReliabilityLogic.EXIT_REASON_USER_REQUESTED, 0,
                "iAwareF[]"),
            "empty iAwareF[] -> NONE");
        checkEq(ReliabilityLogic.AppExitHint.NONE,
            ReliabilityLogic.classifyAppExitReason(ReliabilityLogic.EXIT_REASON_USER_REQUESTED, 0, null),
            "null description USER_REQUESTED -> NONE");

        /* Xiaomi HyperOS / MIUI MiResMonitor, PowerKeeper & Millet under OTHER(13), EXCESSIVE_RESOURCE(9), USER_REQUESTED(10) */
        checkEq(ReliabilityLogic.AppExitHint.OEM_WAKELOCK_KILL,
            ReliabilityLogic.classifyAppExitReason(
                ReliabilityLogic.EXIT_REASON_OTHER, 0,
                "UserDefined:MiResMonitor:wakelock"),
            "OTHER MiResMonitor:wakelock -> OEM_WAKELOCK_KILL");
        checkEq(ReliabilityLogic.AppExitHint.OEM_WAKELOCK_KILL,
            ReliabilityLogic.classifyAppExitReason(
                ReliabilityLogic.EXIT_REASON_OTHER, 0,
                "USERDEFINED:MIRESMONITOR:WAKE_LOCK"),
            "case-insensitive OTHER MiResMonitor:wake_lock -> OEM_WAKELOCK_KILL");
        checkEq(ReliabilityLogic.AppExitHint.OEM_WAKELOCK_KILL,
            ReliabilityLogic.classifyAppExitReason(
                ReliabilityLogic.EXIT_REASON_EXCESSIVE_RESOURCE_USAGE, 0,
                "UserDefined:MiResMonitor:wakelock"),
            "EXCESSIVE_RESOURCE MiResMonitor:wakelock -> OEM_WAKELOCK_KILL");
        checkEq(ReliabilityLogic.AppExitHint.OEM_WAKELOCK_KILL,
            ReliabilityLogic.classifyAppExitReason(
                ReliabilityLogic.EXIT_REASON_USER_REQUESTED, 0,
                "UserDefined:MiResMonitor:wakelock"),
            "USER_REQUESTED MiResMonitor:wakelock -> OEM_WAKELOCK_KILL");
        checkEq(ReliabilityLogic.AppExitHint.OEM_WAKELOCK_KILL,
            ReliabilityLogic.classifyAppExitReason(
                ReliabilityLogic.EXIT_REASON_OTHER, 0,
                "com.miui.powerkeeper:wakelock"),
            "OTHER powerkeeper:wakelock -> OEM_WAKELOCK_KILL");
        checkEq(ReliabilityLogic.AppExitHint.OEM_WAKELOCK_KILL,
            ReliabilityLogic.classifyAppExitReason(
                ReliabilityLogic.EXIT_REASON_OTHER, 0,
                "mi_res_monitor:wakelock"),
            "OTHER mi_res_monitor:wakelock -> OEM_WAKELOCK_KILL");
        checkEq(ReliabilityLogic.AppExitHint.OEM_WAKELOCK_KILL,
            ReliabilityLogic.classifyAppExitReason(
                ReliabilityLogic.EXIT_REASON_OTHER, 0,
                "mi-res-monitor:wakelock"),
            "OTHER mi-res-monitor:wakelock -> OEM_WAKELOCK_KILL");

        checkEq(ReliabilityLogic.AppExitHint.OEM_BG_KILL,
            ReliabilityLogic.classifyAppExitReason(
                ReliabilityLogic.EXIT_REASON_OTHER, 0,
                "UserDefined:MiResMonitor:cpu"),
            "OTHER MiResMonitor:cpu -> OEM_BG_KILL");
        checkEq(ReliabilityLogic.AppExitHint.OEM_BG_KILL,
            ReliabilityLogic.classifyAppExitReason(
                ReliabilityLogic.EXIT_REASON_OTHER, 0,
                "UserDefined:MiResMonitor:bg"),
            "OTHER MiResMonitor:bg -> OEM_BG_KILL");
        checkEq(ReliabilityLogic.AppExitHint.OEM_BG_KILL,
            ReliabilityLogic.classifyAppExitReason(
                ReliabilityLogic.EXIT_REASON_OTHER, 0,
                "UserDefined:MiResMonitor:net"),
            "OTHER MiResMonitor:net -> OEM_BG_KILL");
        checkEq(ReliabilityLogic.AppExitHint.OEM_BG_KILL,
            ReliabilityLogic.classifyAppExitReason(
                ReliabilityLogic.EXIT_REASON_OTHER, 0,
                "UserDefined:MiResMonitor:powerkeeper"),
            "OTHER MiResMonitor:powerkeeper -> OEM_BG_KILL");
        checkEq(ReliabilityLogic.AppExitHint.OEM_BG_KILL,
            ReliabilityLogic.classifyAppExitReason(
                ReliabilityLogic.EXIT_REASON_OTHER, 0,
                "UserDefined:MiResMonitor:millet"),
            "OTHER MiResMonitor:millet -> OEM_BG_KILL");
        checkEq(ReliabilityLogic.AppExitHint.OEM_BG_KILL,
            ReliabilityLogic.classifyAppExitReason(
                ReliabilityLogic.EXIT_REASON_OTHER, 0,
                "UserDefined:millet:freeze"),
            "OTHER standalone millet -> OEM_BG_KILL");
        checkEq(ReliabilityLogic.AppExitHint.OEM_BG_KILL,
            ReliabilityLogic.classifyAppExitReason(
                ReliabilityLogic.EXIT_REASON_USER_REQUESTED, 0,
                "stop today.honkai.oronix due to from pid 2048 (com.miui.powerkeeper)"),
            "USER_REQUESTED powerkeeper -> OEM_BG_KILL");
        checkEq(ReliabilityLogic.AppExitHint.OEM_BG_KILL,
            ReliabilityLogic.classifyAppExitReason(
                ReliabilityLogic.EXIT_REASON_EXCESSIVE_RESOURCE_USAGE, 0,
                "UserDefined:MiResMonitor:cpu"),
            "EXCESSIVE_RESOURCE MiResMonitor:cpu -> OEM_BG_KILL");

        /* FREEZER(14) & SIGNALED(2, status=9/137): Xiaomi OEM markers win, else BATTERY_OR_FREEZER fallback */
        checkEq(ReliabilityLogic.AppExitHint.OEM_BG_KILL,
            ReliabilityLogic.classifyAppExitReason(
                ReliabilityLogic.EXIT_REASON_FREEZER, 0,
                "UserDefined:millet:freeze"),
            "FREEZER millet -> OEM_BG_KILL");
        checkEq(ReliabilityLogic.AppExitHint.OEM_WAKELOCK_KILL,
            ReliabilityLogic.classifyAppExitReason(
                ReliabilityLogic.EXIT_REASON_FREEZER, 0,
                "UserDefined:MiResMonitor:wakelock"),
            "FREEZER MiResMonitor:wakelock -> OEM_WAKELOCK_KILL");
        checkEq(ReliabilityLogic.AppExitHint.BATTERY_OR_FREEZER,
            ReliabilityLogic.classifyAppExitReason(
                ReliabilityLogic.EXIT_REASON_FREEZER, 0, null),
            "FREEZER null desc -> BATTERY_OR_FREEZER");
        checkEq(ReliabilityLogic.AppExitHint.BATTERY_OR_FREEZER,
            ReliabilityLogic.classifyAppExitReason(
                ReliabilityLogic.EXIT_REASON_FREEZER, 0,
                "binder transaction while frozen"),
            "FREEZER generic desc -> BATTERY_OR_FREEZER");
        checkEq(ReliabilityLogic.AppExitHint.OEM_BG_KILL,
            ReliabilityLogic.classifyAppExitReason(
                ReliabilityLogic.EXIT_REASON_SIGNALED, 9,
                "killed by millet"),
            "SIGNALED(9) millet -> OEM_BG_KILL");
        checkEq(ReliabilityLogic.AppExitHint.OEM_WAKELOCK_KILL,
            ReliabilityLogic.classifyAppExitReason(
                ReliabilityLogic.EXIT_REASON_SIGNALED, 137,
                "UserDefined:MiResMonitor:wakelock"),
            "SIGNALED(137) MiResMonitor:wakelock -> OEM_WAKELOCK_KILL");
        checkEq(ReliabilityLogic.AppExitHint.BATTERY_OR_FREEZER,
            ReliabilityLogic.classifyAppExitReason(
                ReliabilityLogic.EXIT_REASON_SIGNALED, 9,
                "killed by system"),
            "SIGNALED(9) generic desc -> BATTERY_OR_FREEZER");
        checkEq(ReliabilityLogic.AppExitHint.NONE,
            ReliabilityLogic.classifyAppExitReason(
                ReliabilityLogic.EXIT_REASON_SIGNALED, 11,
                "UserDefined:millet:freeze"),
            "SIGNALED(11) SIGSEGV stays NONE even if desc mentions millet");

        /* EXCESSIVE_RESOURCE_USAGE preserves BATTERY_OR_FREEZER fallback when no OEM marker matches */
        checkEq(ReliabilityLogic.AppExitHint.BATTERY_OR_FREEZER,
            ReliabilityLogic.classifyAppExitReason(
                ReliabilityLogic.EXIT_REASON_EXCESSIVE_RESOURCE_USAGE, 0,
                "excessive cpu usage"),
            "EXCESSIVE_RESOURCE generic text -> BATTERY_OR_FREEZER");
        checkEq(ReliabilityLogic.AppExitHint.BATTERY_OR_FREEZER,
            ReliabilityLogic.classifyAppExitReason(
                ReliabilityLogic.EXIT_REASON_EXCESSIVE_RESOURCE_USAGE, 0,
                "excessive wakelock usage"),
            "EXCESSIVE_RESOURCE non-OEM wakelock -> BATTERY_OR_FREEZER");
        checkEq(ReliabilityLogic.AppExitHint.BATTERY_OR_FREEZER,
            ReliabilityLogic.classifyAppExitReason(
                ReliabilityLogic.EXIT_REASON_EXCESSIVE_RESOURCE_USAGE, 0, null),
            "EXCESSIVE_RESOURCE null desc -> BATTERY_OR_FREEZER");

        /* Benign OTHER(13) & reason=16 descriptions MUST stay NONE (zero false positives) */
        checkEq(ReliabilityLogic.AppExitHint.NONE,
            ReliabilityLogic.classifyAppExitReason(ReliabilityLogic.EXIT_REASON_OTHER, 0, null),
            "OTHER null desc -> NONE");
        checkEq(ReliabilityLogic.AppExitHint.NONE,
            ReliabilityLogic.classifyAppExitReason(ReliabilityLogic.EXIT_REASON_OTHER, 0, ""),
            "OTHER empty desc -> NONE");
        checkEq(ReliabilityLogic.AppExitHint.NONE,
            ReliabilityLogic.classifyAppExitReason(
                ReliabilityLogic.EXIT_REASON_OTHER, 0,
                "[ISOLATED NOT NEEDED] isolated not needed"),
            "OTHER isolated not needed -> NONE");
        checkEq(ReliabilityLogic.AppExitHint.NONE,
            ReliabilityLogic.classifyAppExitReason(
                ReliabilityLogic.EXIT_REASON_OTHER, 0,
                "stop today.honkai.oronix due to clear data"),
            "OTHER clear data -> NONE");
        checkEq(ReliabilityLogic.AppExitHint.NONE,
            ReliabilityLogic.classifyAppExitReason(
                ReliabilityLogic.EXIT_REASON_OTHER, 0,
                "stop today.honkai.oronix due to uninstall"),
            "OTHER uninstall -> NONE");
        checkEq(ReliabilityLogic.AppExitHint.NONE,
            ReliabilityLogic.classifyAppExitReason(
                ReliabilityLogic.EXIT_REASON_OTHER, 0,
                "stop today.honkai.oronix due to package update"),
            "OTHER package update -> NONE");
        checkEq(ReliabilityLogic.AppExitHint.NONE,
            ReliabilityLogic.classifyAppExitReason(
                ReliabilityLogic.EXIT_REASON_OTHER, 0,
                "stop today.honkai.oronix due to killDueToPackageUpdate"),
            "OTHER killDueToPackageUpdate -> NONE");
        checkEq(ReliabilityLogic.AppExitHint.NONE,
            ReliabilityLogic.classifyAppExitReason(
                16, 0,
                "stop today.honkai.oronix due to killDueToPackageUpdate"),
            "REASON_16 killDueToPackageUpdate -> NONE");
        checkEq(ReliabilityLogic.AppExitHint.NONE,
            ReliabilityLogic.classifyAppExitReason(
                ReliabilityLogic.EXIT_REASON_OTHER, 0,
                "remove task"),
            "OTHER generic remove task -> NONE");
        checkEq(ReliabilityLogic.AppExitHint.NONE,
            ReliabilityLogic.classifyAppExitReason(
                ReliabilityLogic.EXIT_REASON_OTHER, 0,
                "wakelock timeout without oem tag"),
            "OTHER bare wakelock without OEM marker -> NONE");
        checkEq(ReliabilityLogic.AppExitHint.NONE,
            ReliabilityLogic.classifyAppExitReason(
                ReliabilityLogic.EXIT_REASON_OTHER, 0,
                "UserDefined:MiResMonitor:clear_data"),
            "OTHER MiResMonitor clear_data -> NONE");
        checkEq(ReliabilityLogic.AppExitHint.NONE,
            ReliabilityLogic.classifyAppExitReason(
                ReliabilityLogic.EXIT_REASON_OTHER, 0,
                "camilletta process exit"),
            "OTHER substring containing millet inside letters -> NONE");

        /* Xiaomi HyperOS SwipeUpClean force-stop (real Redmi K70 Pro / Android 17 HyperOS trace) */
        checkEq(ReliabilityLogic.AppExitHint.OEM_SWIPE_FORCE_STOP,
            ReliabilityLogic.classifyAppExitReason(
                ReliabilityLogic.EXIT_REASON_USER_REQUESTED, 0,
                "[FORCE STOP] stop today.honkai.oronix due to SwipeUpClean"),
            "USER_REQUESTED HyperOS SwipeUpClean -> OEM_SWIPE_FORCE_STOP");
        checkEq(ReliabilityLogic.AppExitHint.OEM_SWIPE_FORCE_STOP,
            ReliabilityLogic.classifyAppExitReason(
                ReliabilityLogic.EXIT_REASON_USER_REQUESTED, 0,
                "[FORCE STOP] stop today.honkai.oronix due to SWIPEUPCLEAN"),
            "case-insensitive USER_REQUESTED SWIPEUPCLEAN -> OEM_SWIPE_FORCE_STOP");
        checkEq(ReliabilityLogic.AppExitHint.OEM_SWIPE_FORCE_STOP,
            ReliabilityLogic.classifyAppExitReason(
                ReliabilityLogic.EXIT_REASON_USER_REQUESTED, 0,
                "[FORCE STOP] stop today.honkai.oronix due to swipe_up_clean"),
            "USER_REQUESTED swipe_up_clean -> OEM_SWIPE_FORCE_STOP");
        checkEq(ReliabilityLogic.AppExitHint.OEM_SWIPE_FORCE_STOP,
            ReliabilityLogic.classifyAppExitReason(
                ReliabilityLogic.EXIT_REASON_USER_REQUESTED, 0,
                "[FORCE STOP] stop today.honkai.oronix due to swipe-up-clean"),
            "USER_REQUESTED swipe-up-clean -> OEM_SWIPE_FORCE_STOP");
        checkEq(ReliabilityLogic.AppExitHint.OEM_SWIPE_FORCE_STOP,
            ReliabilityLogic.classifyAppExitReason(
                ReliabilityLogic.EXIT_REASON_OTHER, 0,
                "[FORCE STOP] stop today.honkai.oronix due to SwipeUpClean"),
            "OTHER HyperOS SwipeUpClean -> OEM_SWIPE_FORCE_STOP");
        checkEq(ReliabilityLogic.AppExitHint.OEM_SWIPE_FORCE_STOP,
            ReliabilityLogic.classifyAppExitReason(
                ReliabilityLogic.EXIT_REASON_OTHER, 0,
                "UserDefined:SwipeUpClean"),
            "OTHER UserDefined:SwipeUpClean -> OEM_SWIPE_FORCE_STOP");

        /* Negative & benign guards around SwipeUpClean */
        checkEq(ReliabilityLogic.AppExitHint.NONE,
            ReliabilityLogic.classifyAppExitReason(
                ReliabilityLogic.EXIT_REASON_USER_REQUESTED, 0,
                "[FORCE STOP] stop today.honkai.oronix due to clear data"),
            "USER_REQUESTED clear data stays NONE");
        checkEq(ReliabilityLogic.AppExitHint.NONE,
            ReliabilityLogic.classifyAppExitReason(
                ReliabilityLogic.EXIT_REASON_USER_REQUESTED, 0,
                "[FORCE STOP] stop today.honkai.oronix due to SwipeUpClean clear data"),
            "benign clear data takes precedence over SwipeUpClean");
        checkEq(ReliabilityLogic.AppExitHint.NONE,
            ReliabilityLogic.classifyAppExitReason(
                ReliabilityLogic.EXIT_REASON_USER_REQUESTED, 0,
                "[ISOLATED NOT NEEDED] SwipeUpClean"),
            "benign [ISOLATED NOT NEEDED] takes precedence over SwipeUpClean");
        checkEq(ReliabilityLogic.AppExitHint.NONE,
            ReliabilityLogic.classifyAppExitReason(
                ReliabilityLogic.EXIT_REASON_USER_REQUESTED, 0,
                "[FORCE STOP] stop today.honkai.oronix due to remove task"),
            "USER_REQUESTED generic remove task stays NONE");
        checkEq(ReliabilityLogic.AppExitHint.NONE,
            ReliabilityLogic.classifyAppExitReason(
                ReliabilityLogic.EXIT_REASON_USER_REQUESTED, 0,
                "[FORCE STOP] stop today.honkai.oronix due to swipe"),
            "USER_REQUESTED bare swipe stays NONE");
        checkEq(ReliabilityLogic.AppExitHint.NONE,
            ReliabilityLogic.classifyAppExitReason(
                ReliabilityLogic.EXIT_REASON_USER_REQUESTED, 0,
                "[FORCE STOP] stop today.honkai.oronix due to clean"),
            "USER_REQUESTED bare clean stays NONE");
        checkEq(ReliabilityLogic.AppExitHint.NONE,
            ReliabilityLogic.classifyAppExitReason(
                ReliabilityLogic.EXIT_REASON_CRASH, 0,
                "[FORCE STOP] stop today.honkai.oronix due to SwipeUpClean"),
            "CRASH with SwipeUpClean text stays NONE");
        checkEq(ReliabilityLogic.AppExitHint.NONE,
            ReliabilityLogic.classifyAppExitReason(
                ReliabilityLogic.EXIT_REASON_SIGNALED, 11,
                "SwipeUpClean"),
            "SIGNALED(11) SIGSEGV stays NONE even if desc mentions SwipeUpClean");
    }

    private static void testMainAppProcessAndSelectPreviousAppExit() {
        final String pkg = "today.honkai.oronix";
        final String webviewProc =
            "com.google.android.webview:sandboxed_process0:org.chromium.content.app.SandboxedProcessService0:0";
        final long maxAge = 24L * 3600_000L;

        /* isMainAppProcess checks */
        check(ReliabilityLogic.isMainAppProcess(pkg, pkg), "exact package match is main process");
        check(ReliabilityLogic.isMainAppProcess(pkg, (String) null), "null processName allowed by 2-arg helper");
        check(ReliabilityLogic.isMainAppProcess(pkg, ""), "empty processName allowed by 2-arg helper");
        check(!ReliabilityLogic.isMainAppProcess(pkg, webviewProc), "webview sandboxed_process is not main");
        check(!ReliabilityLogic.isMainAppProcess(pkg, pkg + ":sandboxed_process0"), "pkg:sandboxed_process0 is not main");
        check(!ReliabilityLogic.isMainAppProcess(pkg, pkg + ":isolated"), "pkg:isolated is not main");
        check(!ReliabilityLogic.isMainAppProcess(pkg, "com.android.webview"), "webview proc is not main");
        check(!ReliabilityLogic.isMainAppProcess(pkg, pkg + ":remote"), "other child process is not main");
        check(!ReliabilityLogic.isMainAppProcess(pkg, "com.other.app"), "other package is not main");

        /* Record-level isolated-not-needed defense even with null or matching processName */
        check(!ReliabilityLogic.isMainAppProcess(pkg,
            new ReliabilityLogic.AppExitRecord(null, 1000L, ReliabilityLogic.EXIT_REASON_OTHER, 0,
                "[ISOLATED NOT NEEDED] isolated not needed")),
            "null proc + ISOLATED NOT NEEDED is not main");
        check(!ReliabilityLogic.isMainAppProcess(pkg,
            new ReliabilityLogic.AppExitRecord(pkg, 1000L, ReliabilityLogic.EXIT_REASON_OTHER, 0,
                "[ISOLATED NOT NEEDED] isolated not needed")),
            "matching proc + OTHER + ISOLATED NOT NEEDED is not main");
        check(ReliabilityLogic.isMainAppProcess(pkg,
            new ReliabilityLogic.AppExitRecord("", 1000L, ReliabilityLogic.EXIT_REASON_LOW_MEMORY, 0, "low memory")),
            "empty proc + non-isolated description is main");

        /* Exact OX-F72A67 5-record trace */
        long ts235915 = 1798156755000L; /* 2026-12-24T23:59:15Z */
        long ts232642 = 1798154802000L; /* 2026-12-24T23:26:42Z */
        long ts232635 = 1798154795000L; /* 2026-12-24T23:26:35Z */
        long nowAfterSwipe = ts235915 + 60_000L;

        ReliabilityLogic.AppExitRecord rec0IsoSwipe = new ReliabilityLogic.AppExitRecord(
            webviewProc, ts235915, ReliabilityLogic.EXIT_REASON_OTHER, 0,
            "[ISOLATED NOT NEEDED] isolated not needed");
        ReliabilityLogic.AppExitRecord rec1MainSwipe = new ReliabilityLogic.AppExitRecord(
            pkg, ts235915, ReliabilityLogic.EXIT_REASON_USER_REQUESTED, 0,
            "[FORCE STOP] stop today.honkai.oronix due to from pid 3187 (system) iAwareF[SystemManagerSwipeUp] 272ms");
        ReliabilityLogic.AppExitRecord rec2ClearData = new ReliabilityLogic.AppExitRecord(
            pkg, ts232642, ReliabilityLogic.EXIT_REASON_USER_REQUESTED, 0,
            "[FORCE STOP] stop today.honkai.oronix due to clear data");
        ReliabilityLogic.AppExitRecord rec3IsoBg = new ReliabilityLogic.AppExitRecord(
            webviewProc, ts232635, ReliabilityLogic.EXIT_REASON_OTHER, 0,
            "[ISOLATED NOT NEEDED] isolated not needed");
        ReliabilityLogic.AppExitRecord rec4MainBg = new ReliabilityLogic.AppExitRecord(
            pkg, ts232635, ReliabilityLogic.EXIT_REASON_USER_REQUESTED, 0,
            "[FORCE STOP] stop today.honkai.oronix due to from pid 3187 (system) iAwareF[SystemManager] 312ms");

        List<ReliabilityLogic.AppExitRecord> oxTrace = Arrays.asList(
            rec0IsoSwipe, rec1MainSwipe, rec2ClearData, rec3IsoBg, rec4MainBg);

        ReliabilityLogic.AppExitSelection selFull = ReliabilityLogic.selectPreviousAppExit(
            oxTrace, pkg, 0L, nowAfterSwipe, maxAge);
        checkEq(ts235915, selFull.newestMainExitTs, "OX-F72A67 newestMainExitTs");
        checkEq(rec1MainSwipe, selFull.selectedRecord, "OX-F72A67 isolated index 0 does not mask SystemManagerSwipeUp");
        checkEq(ReliabilityLogic.AppExitHint.OEM_SWIPE_FORCE_STOP, selFull.hint, "OX-F72A67 hint is OEM_SWIPE_FORCE_STOP");

        /* Re-running with lastSeenTs == newestMainExitTs suppresses duplicate reporting */
        ReliabilityLogic.AppExitSelection selSeen = ReliabilityLogic.selectPreviousAppExit(
            oxTrace, pkg, ts235915, nowAfterSwipe, maxAge);
        checkEq(ts235915, selSeen.newestMainExitTs, "already-seen keeps newestMainExitTs");
        checkEq(null, selSeen.selectedRecord, "already-seen returns null record");
        checkEq(ReliabilityLogic.AppExitHint.NONE, selSeen.hint, "already-seen returns NONE");

        /* Snapshot right after 23:26:35 iAwareF[SystemManager]: isolated at index 0 must not mask OEM_BG_KILL */
        ReliabilityLogic.AppExitSelection selBg = ReliabilityLogic.selectPreviousAppExit(
            Arrays.asList(rec3IsoBg, rec4MainBg), pkg, 0L, ts232635 + 30_000L, maxAge);
        checkEq(ts232635, selBg.newestMainExitTs, "bg kill newestMainExitTs");
        checkEq(rec4MainBg, selBg.selectedRecord, "isolated does not mask SystemManager bg kill");
        checkEq(ReliabilityLogic.AppExitHint.OEM_BG_KILL, selBg.hint, "bg kill hint is OEM_BG_KILL");

        /* Snapshot right after 23:26:42 clear data: newest main exit is benign clear data, suppresses older 23:26:35 kill */
        ReliabilityLogic.AppExitSelection selClear = ReliabilityLogic.selectPreviousAppExit(
            Arrays.asList(rec2ClearData, rec3IsoBg, rec4MainBg), pkg, 0L, ts232642 + 30_000L, maxAge);
        checkEq(ts232642, selClear.newestMainExitTs, "clear data updates newestMainExitTs to 23:26:42");
        checkEq(null, selClear.selectedRecord, "clear data suppresses older pre-clear-data kill");
        checkEq(ReliabilityLogic.AppExitHint.NONE, selClear.hint, "clear data hint is NONE");

        /* Isolated exit at same ms or even +50ms later must not mask LOW_MEMORY / SIGNALED(9) or advance newestMainExitTs */
        long tsKill = 1_700_000_000_000L;
        ReliabilityLogic.AppExitRecord isoLater = new ReliabilityLogic.AppExitRecord(
            webviewProc, tsKill + 50L, ReliabilityLogic.EXIT_REASON_OTHER, 0,
            "[ISOLATED NOT NEEDED] isolated not needed");
        ReliabilityLogic.AppExitRecord mainOom = new ReliabilityLogic.AppExitRecord(
            pkg, tsKill, ReliabilityLogic.EXIT_REASON_LOW_MEMORY, 0, "low memory");
        ReliabilityLogic.AppExitSelection selOom = ReliabilityLogic.selectPreviousAppExit(
            Arrays.asList(isoLater, mainOom), pkg, 0L, tsKill + 10_000L, maxAge);
        checkEq(tsKill, selOom.newestMainExitTs, "newestMainExitTs ignores +50ms isolated timestamp");
        checkEq(mainOom, selOom.selectedRecord, "isolated does not mask LOW_MEMORY");
        checkEq(ReliabilityLogic.AppExitHint.OOM, selOom.hint, "LOW_MEMORY -> OOM");

        ReliabilityLogic.AppExitRecord mainSig9 = new ReliabilityLogic.AppExitRecord(
            pkg, tsKill, ReliabilityLogic.EXIT_REASON_SIGNALED, 9, "");
        ReliabilityLogic.AppExitSelection selSig9 = ReliabilityLogic.selectPreviousAppExit(
            Arrays.asList(isoLater, mainSig9), pkg, 0L, tsKill + 10_000L, maxAge);
        checkEq(tsKill, selSig9.newestMainExitTs, "SIGNALED(9) newestMainExitTs");
        checkEq(mainSig9, selSig9.selectedRecord, "isolated does not mask SIGNALED(9)");
        checkEq(ReliabilityLogic.AppExitHint.BATTERY_OR_FREEZER, selSig9.hint, "SIGNALED(9) -> BATTERY_OR_FREEZER");

        /* Isolated-only list: newestMainExitTs stays 0 so KEY_LAST_SEEN_APP_EXIT_TS is never poisoned */
        ReliabilityLogic.AppExitSelection selIsoOnly = ReliabilityLogic.selectPreviousAppExit(
            Collections.singletonList(isoLater), pkg, 0L, tsKill + 10_000L, maxAge);
        checkEq(0L, selIsoOnly.newestMainExitTs, "isolated-only newestMainExitTs must be 0");
        checkEq(null, selIsoOnly.selectedRecord, "isolated-only selectedRecord is null");
        checkEq(ReliabilityLogic.AppExitHint.NONE, selIsoOnly.hint, "isolated-only hint is NONE");

        /* Stale main exit beyond maxAgeMs advances newestMainExitTs but does not trigger incident */
        ReliabilityLogic.AppExitSelection selStale = ReliabilityLogic.selectPreviousAppExit(
            Collections.singletonList(mainOom), pkg, 0L, tsKill + maxAge + 1L, maxAge);
        checkEq(tsKill, selStale.newestMainExitTs, "stale exit still reports newestMainExitTs");
        checkEq(null, selStale.selectedRecord, "stale exit returns null selectedRecord");
        checkEq(ReliabilityLogic.AppExitHint.NONE, selStale.hint, "stale exit returns NONE");

        /* Exact OX-CD3EA7 Xiaomi Pad 7S Pro HyperOS (API 37) trace */
        long ts064910 = 1798181350000L; /* 2026-12-25T06:49:10Z */
        long ts045626 = 1798174586000L; /* 2026-12-25T04:56:26Z */

        ReliabilityLogic.AppExitRecord miRec0IsoUpdate = new ReliabilityLogic.AppExitRecord(
            webviewProc, ts064910, ReliabilityLogic.EXIT_REASON_OTHER, 0,
            "[ISOLATED NOT NEEDED] isolated not needed");
        ReliabilityLogic.AppExitRecord miRec1PkgUpdate = new ReliabilityLogic.AppExitRecord(
            pkg, ts064910, 16, 0,
            "stop today.honkai.oronix due to killDueToPackageUpdate");
        ReliabilityLogic.AppExitRecord miRec2IsoWakeLock = new ReliabilityLogic.AppExitRecord(
            webviewProc, ts045626, ReliabilityLogic.EXIT_REASON_OTHER, 0,
            "UserDefined:MiResMonitor:wakelock");
        ReliabilityLogic.AppExitRecord miRec3MainWakeLock = new ReliabilityLogic.AppExitRecord(
            pkg, ts045626, ReliabilityLogic.EXIT_REASON_OTHER, 0,
            "UserDefined:MiResMonitor:wakelock");

        /* Snapshot right after 04:56:26Z MiResMonitor:wakelock: paired [isolated] + main picks main -> OEM_WAKELOCK_KILL */
        ReliabilityLogic.AppExitSelection selMiWake = ReliabilityLogic.selectPreviousAppExit(
            Arrays.asList(miRec2IsoWakeLock, miRec3MainWakeLock), pkg, 0L, ts045626 + 30_000L, maxAge);
        checkEq(ts045626, selMiWake.newestMainExitTs, "OX-CD3EA7 wakelock newestMainExitTs");
        checkEq(miRec3MainWakeLock, selMiWake.selectedRecord,
            "OX-CD3EA7 selects main process MiResMonitor:wakelock record");
        checkEq(ReliabilityLogic.AppExitHint.OEM_WAKELOCK_KILL, selMiWake.hint,
            "OX-CD3EA7 hint is OEM_WAKELOCK_KILL");

        /* Isolated MiResMonitor:wakelock arriving +50ms later must neither mask main nor advance newestMainExitTs */
        ReliabilityLogic.AppExitRecord miIsoWakeLater = new ReliabilityLogic.AppExitRecord(
            webviewProc, ts045626 + 50L, ReliabilityLogic.EXIT_REASON_OTHER, 0,
            "UserDefined:MiResMonitor:wakelock");
        ReliabilityLogic.AppExitSelection selMiWakeLater = ReliabilityLogic.selectPreviousAppExit(
            Arrays.asList(miIsoWakeLater, miRec3MainWakeLock), pkg, 0L, ts045626 + 30_000L, maxAge);
        checkEq(ts045626, selMiWakeLater.newestMainExitTs, "isolated +50ms MiResMonitor does not shift newestMainExitTs");
        checkEq(miRec3MainWakeLock, selMiWakeLater.selectedRecord, "isolated +50ms MiResMonitor does not mask main");
        checkEq(ReliabilityLogic.AppExitHint.OEM_WAKELOCK_KILL, selMiWakeLater.hint, "isolated +50ms hint is OEM_WAKELOCK_KILL");

        /* Isolated-only MiResMonitor:wakelock must NOT trigger an app post-mortem */
        ReliabilityLogic.AppExitSelection selMiIsoOnly = ReliabilityLogic.selectPreviousAppExit(
            Collections.singletonList(miRec2IsoWakeLock), pkg, 0L, ts045626 + 30_000L, maxAge);
        checkEq(0L, selMiIsoOnly.newestMainExitTs, "isolated-only MiResMonitor newestMainExitTs is 0");
        checkEq(null, selMiIsoOnly.selectedRecord, "isolated-only MiResMonitor returns null record");
        checkEq(ReliabilityLogic.AppExitHint.NONE, selMiIsoOnly.hint, "isolated-only MiResMonitor hint is NONE");

        /* Full 4-record OX-CD3EA7 list after 06:49:10Z package update: benign REASON_16 supersedes older wakelock kill */
        ReliabilityLogic.AppExitSelection selMiFull = ReliabilityLogic.selectPreviousAppExit(
            Arrays.asList(miRec0IsoUpdate, miRec1PkgUpdate, miRec2IsoWakeLock, miRec3MainWakeLock),
            pkg, 0L, ts064910 + 60_000L, maxAge);
        checkEq(ts064910, selMiFull.newestMainExitTs, "OX-CD3EA7 full list advances newestMainExitTs to package update");
        checkEq(null, selMiFull.selectedRecord, "OX-CD3EA7 package update suppresses older pre-update wakelock kill");
        checkEq(ReliabilityLogic.AppExitHint.NONE, selMiFull.hint, "OX-CD3EA7 package update hint is NONE");

        /* Real Xiaomi Redmi K70 Pro HyperOS (Android 17) 5-record SwipeUpClean trace */
        long tsK70Latest = 1798256000000L;
        ReliabilityLogic.AppExitRecord k70Iso = new ReliabilityLogic.AppExitRecord(
            webviewProc, tsK70Latest + 20L, ReliabilityLogic.EXIT_REASON_OTHER, 0,
            "[ISOLATED NOT NEEDED] isolated not needed");
        ReliabilityLogic.AppExitRecord k70Swipe0 = new ReliabilityLogic.AppExitRecord(
            pkg, tsK70Latest, ReliabilityLogic.EXIT_REASON_USER_REQUESTED, 0,
            "[FORCE STOP] stop today.honkai.oronix due to SwipeUpClean");
        ReliabilityLogic.AppExitRecord k70Swipe1 = new ReliabilityLogic.AppExitRecord(
            pkg, tsK70Latest - 600_000L, ReliabilityLogic.EXIT_REASON_USER_REQUESTED, 0,
            "[FORCE STOP] stop today.honkai.oronix due to SwipeUpClean");
        ReliabilityLogic.AppExitSelection selK70 = ReliabilityLogic.selectPreviousAppExit(
            Arrays.asList(k70Iso, k70Swipe0, k70Swipe1), pkg, 0L, tsK70Latest + 30_000L, maxAge);
        checkEq(tsK70Latest, selK70.newestMainExitTs, "K70 Pro SwipeUpClean newestMainExitTs ignores +20ms isolated");
        checkEq(k70Swipe0, selK70.selectedRecord, "K70 Pro selects newest SwipeUpClean main record");
        checkEq(ReliabilityLogic.AppExitHint.OEM_SWIPE_FORCE_STOP, selK70.hint,
            "K70 Pro SwipeUpClean hint is OEM_SWIPE_FORCE_STOP");

        /* Post-mortem Diagnosis builder checks */
        ReliabilityLogic.Diagnosis dOemBg = ReliabilityLogic.buildAppExitDiagnosis(
            ReliabilityLogic.AppExitHint.OEM_BG_KILL, ReliabilityLogic.EXIT_REASON_USER_REQUESTED, 0,
            36, ReliabilityLogic.PHANTOM_SETTING_ENABLED_OR_DEFAULT, true, 4L * GIB, 12L * GIB);
        checkEq(ReliabilityLogic.Verdict.OEM_BG_KILL, dOemBg.verdict, "OEM_BG_KILL verdict");
        checkEq(ReliabilityLogic.Confidence.HIGH, dOemBg.confidence, "OEM_BG_KILL HIGH confidence");
        check(!dOemBg.showPhantomFix && !dOemBg.showBatteryOptFix && !dOemBg.showOomTips,
            "OEM_BG_KILL with battery unrestricted hides unrelated phantom/battery/oom cards");
        check(dOemBg.telemetrySummary.contains("exitReason=10 status=0"), "OEM_BG_KILL telemetry summary");

        ReliabilityLogic.Diagnosis dOemWakeUnrestricted = ReliabilityLogic.buildAppExitDiagnosis(
            ReliabilityLogic.AppExitHint.OEM_WAKELOCK_KILL, ReliabilityLogic.EXIT_REASON_OTHER, 0,
            37, ReliabilityLogic.PHANTOM_SETTING_ENABLED_OR_DEFAULT, true, 6L * GIB, 16L * GIB);
        checkEq(ReliabilityLogic.Verdict.OEM_WAKELOCK_KILL, dOemWakeUnrestricted.verdict,
            "OEM_WAKELOCK_KILL verdict");
        checkEq(ReliabilityLogic.Confidence.HIGH, dOemWakeUnrestricted.confidence,
            "OEM_WAKELOCK_KILL HIGH confidence");
        check(!dOemWakeUnrestricted.showPhantomFix && !dOemWakeUnrestricted.useLegacyApi31Adb
                && !dOemWakeUnrestricted.showBatteryOptFix && !dOemWakeUnrestricted.showOomTips,
            "OEM_WAKELOCK_KILL with battery unrestricted hides phantom/battery/oom cards");
        check(dOemWakeUnrestricted.telemetrySummary.contains("API 37")
                && dOemWakeUnrestricted.telemetrySummary.contains("battery=unrestricted")
                && dOemWakeUnrestricted.telemetrySummary.contains("exitReason=13 status=0")
                && !dOemWakeUnrestricted.telemetrySummary.contains("lowMem=yes"),
            "OEM_WAKELOCK_KILL telemetry summary: " + dOemWakeUnrestricted.telemetrySummary);

        ReliabilityLogic.Diagnosis dOemWakeOptimized = ReliabilityLogic.buildAppExitDiagnosis(
            ReliabilityLogic.AppExitHint.OEM_WAKELOCK_KILL, ReliabilityLogic.EXIT_REASON_OTHER, 0,
            31, ReliabilityLogic.PHANTOM_SETTING_UNKNOWN, false, 6L * GIB, 16L * GIB);
        checkEq(ReliabilityLogic.Verdict.OEM_WAKELOCK_KILL, dOemWakeOptimized.verdict,
            "OEM_WAKELOCK_KILL optimized verdict");
        checkEq(ReliabilityLogic.Confidence.HIGH, dOemWakeOptimized.confidence,
            "OEM_WAKELOCK_KILL optimized HIGH confidence");
        check(!dOemWakeOptimized.showPhantomFix && !dOemWakeOptimized.useLegacyApi31Adb
                && dOemWakeOptimized.showBatteryOptFix && !dOemWakeOptimized.showOomTips,
            "OEM_WAKELOCK_KILL with battery optimized shows battery fix and hides phantom/oom cards");
        check(dOemWakeOptimized.telemetrySummary.contains("exitReason=13 status=0"),
            "OEM_WAKELOCK_KILL optimized telemetry summary");

        ReliabilityLogic.Diagnosis dOemSwipe = ReliabilityLogic.buildAppExitDiagnosis(
            ReliabilityLogic.AppExitHint.OEM_SWIPE_FORCE_STOP, ReliabilityLogic.EXIT_REASON_USER_REQUESTED, 0,
            36, ReliabilityLogic.PHANTOM_SETTING_ENABLED_OR_DEFAULT, false, 4L * GIB, 12L * GIB);
        checkEq(ReliabilityLogic.Verdict.OEM_SWIPE_FORCE_STOP, dOemSwipe.verdict, "OEM_SWIPE_FORCE_STOP verdict");
        checkEq(ReliabilityLogic.Confidence.HIGH, dOemSwipe.confidence, "OEM_SWIPE_FORCE_STOP HIGH confidence");
        check(!dOemSwipe.showPhantomFix && dOemSwipe.showBatteryOptFix && !dOemSwipe.showOomTips,
            "OEM_SWIPE_FORCE_STOP with battery optimized still surfaces battery fix, hides phantom fix");

        ReliabilityLogic.Diagnosis dOom = ReliabilityLogic.buildAppExitDiagnosis(
            ReliabilityLogic.AppExitHint.OOM, ReliabilityLogic.EXIT_REASON_LOW_MEMORY, 0,
            34, ReliabilityLogic.PHANTOM_SETTING_ENABLED_OR_DEFAULT, false, 300L * MIB, 8L * GIB);
        checkEq(ReliabilityLogic.Verdict.OOM_LMKD_LIKELY, dOom.verdict, "OOM verdict");
        check(dOom.showOomTips && dOom.showBatteryOptFix && dOom.showPhantomFix, "OOM action flags");
        check(dOom.telemetrySummary.contains("lowMem=yes") && dOom.telemetrySummary.contains("exitReason=3 status=0"),
            "OOM telemetry summary");
    }

    private static void testComputeHealthClassification() {
        /* Healthy: NONE, LIGHT, and UNKNOWN with ample RAM */
        ReliabilityLogic.ComputeStatus okNone = ReliabilityLogic.classifyComputeHealth(
            ReliabilityLogic.THERMAL_NONE, 4L * GIB, 12L * GIB, 256L * MIB, false);
        checkEq(ReliabilityLogic.ComputeHealth.OK, okNone.level, "THERMAL_NONE + 4/12 GiB -> OK");
        check(!okNone.lowRam && !okNone.thermalThrottling && !okNone.thermalWarm && !okNone.shouldWarn(),
            "OK flags all false");

        ReliabilityLogic.ComputeStatus okLight = ReliabilityLogic.classifyComputeHealth(
            ReliabilityLogic.THERMAL_LIGHT, 2L * GIB, 8L * GIB, 200L * MIB, false);
        checkEq(ReliabilityLogic.ComputeHealth.OK, okLight.level, "THERMAL_LIGHT + 2/8 GiB -> OK");
        check(!okLight.shouldWarn(), "THERMAL_LIGHT does not warn");

        ReliabilityLogic.ComputeStatus okUnknown = ReliabilityLogic.classifyComputeHealth(
            ReliabilityLogic.THERMAL_UNKNOWN, -1L, -1L, -1L, false);
        checkEq(ReliabilityLogic.ComputeHealth.OK, okUnknown.level, "unknown thermal + unknown mem -> OK");
        check(!okUnknown.lowRam && !okUnknown.shouldWarn(), "unknown mem does not trigger lowRam");

        /* Boundary: exactly 768 MiB on 4 GiB (19.2% >= 10%) with threshold 200 MiB (768 > 400) -> OK */
        ReliabilityLogic.ComputeStatus okBoundary = ReliabilityLogic.classifyComputeHealth(
            ReliabilityLogic.THERMAL_NONE, 768L * MIB, 4L * GIB, 200L * MIB, false);
        checkEq(ReliabilityLogic.ComputeHealth.OK, okBoundary.level, "768 MiB / 4 GiB boundary -> OK");

        /* Warm: THERMAL_MODERATE -> WARM (no toast warning) */
        ReliabilityLogic.ComputeStatus warm = ReliabilityLogic.classifyComputeHealth(
            ReliabilityLogic.THERMAL_MODERATE, 4L * GIB, 12L * GIB, 256L * MIB, false);
        checkEq(ReliabilityLogic.ComputeHealth.WARM, warm.level, "THERMAL_MODERATE -> WARM");
        check(warm.thermalWarm && !warm.thermalThrottling && !warm.lowRam && !warm.shouldWarn(),
            "WARM sets thermalWarm only and does not warn");

        /* Throttling: THERMAL_SEVERE..SHUTDOWN -> THROTTLING (warns) */
        for (int th : new int[]{
            ReliabilityLogic.THERMAL_SEVERE,
            ReliabilityLogic.THERMAL_CRITICAL,
            ReliabilityLogic.THERMAL_EMERGENCY,
            ReliabilityLogic.THERMAL_SHUTDOWN
        }) {
            ReliabilityLogic.ComputeStatus thr = ReliabilityLogic.classifyComputeHealth(
                th, 4L * GIB, 12L * GIB, 256L * MIB, false);
            checkEq(ReliabilityLogic.ComputeHealth.THROTTLING, thr.level, "thermal " + th + " -> THROTTLING");
            check(thr.thermalThrottling && !thr.thermalWarm && !thr.lowRam && thr.shouldWarn(),
                "thermal " + th + " flags");
        }

        /* Low RAM branch 1: amLowMemory=true */
        ReliabilityLogic.ComputeStatus lowAm = ReliabilityLogic.classifyComputeHealth(
            ReliabilityLogic.THERMAL_NONE, -1L, -1L, -1L, true);
        checkEq(ReliabilityLogic.ComputeHealth.LOW_RAM, lowAm.level, "amLowMemory -> LOW_RAM");
        check(lowAm.lowRam && lowAm.shouldWarn(), "amLowMemory warns");

        /* Low RAM branch 2: avail <= 2 * lowMemThreshold */
        ReliabilityLogic.ComputeStatus lowThresh2x = ReliabilityLogic.classifyComputeHealth(
            ReliabilityLogic.THERMAL_NONE, 1000L * MIB, 8L * GIB, 500L * MIB, false);
        checkEq(ReliabilityLogic.ComputeHealth.LOW_RAM, lowThresh2x.level, "avail <= 2x threshold -> LOW_RAM");
        check(lowThresh2x.lowRam && lowThresh2x.shouldWarn(), "2x threshold warns");

        /* Low RAM branch 3: avail < 768 MiB */
        ReliabilityLogic.ComputeStatus lowAbs = ReliabilityLogic.classifyComputeHealth(
            ReliabilityLogic.THERMAL_NONE, 767L * MIB, 4L * GIB, 200L * MIB, false);
        checkEq(ReliabilityLogic.ComputeHealth.LOW_RAM, lowAbs.level, "avail < 768 MiB -> LOW_RAM");
        check(lowAbs.lowRam && lowAbs.shouldWarn(), "<768 MiB warns");

        /* Low RAM branch 4: avail < 10% of total (e.g. 1000 MiB on 12 GiB = 8.1%) */
        ReliabilityLogic.ComputeStatus lowPct10 = ReliabilityLogic.classifyComputeHealth(
            ReliabilityLogic.THERMAL_NONE, 1000L * MIB, 12L * GIB, 200L * MIB, false);
        checkEq(ReliabilityLogic.ComputeHealth.LOW_RAM, lowPct10.level, "avail < 10% total -> LOW_RAM");
        check(lowPct10.lowRam && lowPct10.shouldWarn(), "<10% total warns");

        /* Priority: LOW_RAM > THROTTLING > WARM > OK */
        ReliabilityLogic.ComputeStatus both = ReliabilityLogic.classifyComputeHealth(
            ReliabilityLogic.THERMAL_CRITICAL, 512L * MIB, 12L * GIB, 256L * MIB, false);
        checkEq(ReliabilityLogic.ComputeHealth.LOW_RAM, both.level, "LOW_RAM outranks THROTTLING");
        check(both.lowRam && both.thermalThrottling && !both.thermalWarm && both.shouldWarn(),
            "combined LOW_RAM + THROTTLING preserves both booleans");
    }

    public static void main(String[] args) {
        testUserStoppedAndInteractiveShell();
        testOomTextAndScoringMatrix();
        testPhantomScoringAndApiGating();
        testResolvePhantomMonitorSettingAndCapEnforcement();
        testParseMemInfoKb();
        testParseNixGcSummary();
        testBatteryGuideGating();
        testGcReclaimMode();
        testAdbCommandsAndTelemetryAndAppExit();
        testMainAppProcessAndSelectPreviousAppExit();
        testComputeHealthClassification();
        System.out.println("ReliabilityLogicTest: " + passed + " checks passed");
    }
}
