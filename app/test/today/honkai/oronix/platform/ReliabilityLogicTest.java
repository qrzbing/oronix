package today.honkai.oronix.platform;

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
        testParseMemInfoKb();
        testParseNixGcSummary();
        testBatteryGuideGating();
        testGcReclaimMode();
        testAdbCommandsAndTelemetryAndAppExit();
        testComputeHealthClassification();
        System.out.println("ReliabilityLogicTest: " + passed + " checks passed");
    }
}
