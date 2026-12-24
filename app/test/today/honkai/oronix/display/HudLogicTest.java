package today.honkai.oronix.display;

public final class HudLogicTest {
    private static int passed = 0;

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

    public static void main(String[] args) {
        /* 1. Bitfield pack / unpack symmetry & sign bit guard */
        long allFlags = HudLogic.FLAG_GPU_AVAILABLE
            | HudLogic.FLAG_UBWC
            | HudLogic.FLAG_SYNC_FD_CAP
            | HudLogic.FLAG_SYNC_EXPORT_OK
            | HudLogic.FLAG_SYNC_POLL_FB
            | HudLogic.FLAG_HAS_SC
            | HudLogic.FLAG_SUB_ACTIVE;
        long packed = HudLogic.pack(0xABCDEF, 0x123456, HudLogic.MODE_SC_SHM, HudLogic.MODE_DMABUF, allFlags);
        check(packed > 0L, "packed stats must be strictly positive (bit 63 clear)");
        check(HudLogic.isValid(packed), "packed sample is valid");
        check(!HudLogic.isValid(0L), "0L is invalid");
        check(!HudLogic.isValid(-1L), "-1L (busy) is invalid");
        check(!HudLogic.isValid(HudLogic.FLAG_GPU_AVAILABLE), "missing FLAG_VALID is invalid");
        checkEq(0xABCDEF, HudLogic.topFrames(packed), "topFrames unpacked");
        checkEq(0x123456, HudLogic.subFrames(packed), "subFrames unpacked");
        checkEq(HudLogic.MODE_SC_SHM, HudLogic.topMode(packed), "topMode unpacked");
        checkEq(HudLogic.MODE_DMABUF, HudLogic.subMode(packed), "subMode unpacked");
        check(HudLogic.hasFlag(packed, HudLogic.FLAG_GPU_AVAILABLE), "FLAG_GPU_AVAILABLE");
        check(HudLogic.hasFlag(packed, HudLogic.FLAG_UBWC), "FLAG_UBWC");
        check(HudLogic.hasFlag(packed, HudLogic.FLAG_SYNC_FD_CAP), "FLAG_SYNC_FD_CAP");
        check(HudLogic.hasFlag(packed, HudLogic.FLAG_SYNC_EXPORT_OK), "FLAG_SYNC_EXPORT_OK");
        check(HudLogic.hasFlag(packed, HudLogic.FLAG_SYNC_POLL_FB), "FLAG_SYNC_POLL_FB");
        check(HudLogic.hasFlag(packed, HudLogic.FLAG_HAS_SC), "FLAG_HAS_SC");
        check(HudLogic.hasFlag(packed, HudLogic.FLAG_SUB_ACTIVE), "FLAG_SUB_ACTIVE");

        /* 2. 24-bit unsigned wraparound delta24 */
        checkEq(0L, HudLogic.delta24(0, 0), "delta24 zero");
        checkEq(15L, HudLogic.delta24(115, 100), "delta24 normal");
        checkEq(1L, HudLogic.delta24(0, 0xFFFFFF), "delta24 wrap by 1");
        checkEq(60L, HudLogic.delta24(55, 0xFFFFFB), "delta24 wrap across boundary");
        checkEq(0xFFFFFFL, HudLogic.delta24(99, 100), "delta24 full 24-bit wrap");

        /* 3. Tracker lifecycle: warmup, busy skip, jitter (<100ms), EMA, instant idle snap, suspend (>5000ms), invalid reset */
        long gpuFastFlags = HudLogic.FLAG_GPU_AVAILABLE | HudLogic.FLAG_UBWC
            | HudLogic.FLAG_SYNC_FD_CAP | HudLogic.FLAG_SYNC_EXPORT_OK | HudLogic.FLAG_HAS_SC;
        HudLogic.Tracker tr = new HudLogic.Tracker();

        // Busy before warmup -> null, no baseline
        check(tr.sample(-1L, 1000L) == null, "busy before warmup returns null");
        // Invalid (0L) before warmup -> null
        check(tr.sample(0L, 1000L) == null, "invalid 0L returns null");

        // Warmup sample (no frames yet, mode NONE) -> "-- FPS"
        HudLogic.Sample s0 = tr.sample(HudLogic.pack(10, 0, HudLogic.MODE_NONE, HudLogic.MODE_NONE, gpuFastFlags), 1000L);
        check(s0 != null, "warmup sample non-null");
        checkEq(-1, s0.fps, "warmup fps == -1");
        check(s0.idle, "warmup is idle");
        checkEq(HudLogic.TONE_GPU_FAST, s0.tone, "warmup GPU fast tone");
        checkEq("Turnip · -- FPS", HudLogic.formatBadge(s0), "warmup badge");

        // Jitter (< 100ms) -> null, baseline preserved at t=1000, top=10
        check(tr.sample(HudLogic.pack(15, 0, HudLogic.MODE_DMABUF, HudLogic.MODE_NONE, gpuFastFlags), 1099L) == null,
            "dt < 100ms skipped");
        // Busy (-1L) -> null, baseline preserved at t=1000, top=10
        check(tr.sample(-1L, 1250L) == null, "busy -1L preserves baseline");

        // First active sample at t=1500 (dt=500ms, dTop=60 -> 120 FPS, seeded immediately without EMA lag)
        HudLogic.Sample s1 = tr.sample(HudLogic.pack(70, 0, HudLogic.MODE_DMABUF, HudLogic.MODE_NONE, gpuFastFlags), 1500L);
        check(s1 != null, "active sample 1 non-null");
        checkEq(120, s1.fps, "first active tick seeds raw 120 FPS");
        check(!s1.idle, "active sample not idle");
        checkEq(HudLogic.MODE_DMABUF, s1.effectiveMode, "active dmabuf mode");
        checkEq(HudLogic.TONE_GPU_FAST, s1.tone, "active GPU fast tone");
        checkEq("Turnip · dmabuf · 120 FPS", HudLogic.formatBadge(s1), "120 FPS dmabuf badge");

        // Second active sample at t=2000 (dt=500ms, dTop=30 -> raw 60 FPS; EMA = 0.5*60 + 0.5*120 = 90 FPS)
        HudLogic.Sample s2 = tr.sample(HudLogic.pack(100, 0, HudLogic.MODE_DMABUF, HudLogic.MODE_NONE, gpuFastFlags), 2000L);
        check(s2 != null, "active sample 2 non-null");
        checkEq(90, s2.fps, "EMA blends 120 -> 60 to 90 FPS");
        checkEq("Turnip · dmabuf · 90 FPS", HudLogic.formatBadge(s2), "EMA badge");

        // Instant idle snap at t=2500 (0 frames -> instant 0 FPS, zero EMA tail, preserves lastActiveMode)
        HudLogic.Sample s3 = tr.sample(HudLogic.pack(100, 0, HudLogic.MODE_DMABUF, HudLogic.MODE_NONE, gpuFastFlags), 2500L);
        check(s3 != null, "idle sample non-null");
        checkEq(0, s3.fps, "instant snap to 0 FPS");
        check(s3.idle, "idle flag set");
        checkEq(HudLogic.MODE_DMABUF, s3.effectiveMode, "idle preserves lastActiveMode");
        checkEq("Turnip · dmabuf · 0 FPS", HudLogic.formatBadge(s3), "idle dmabuf badge");

        // Next active sample after idle seeds immediately (not blended with 0)
        HudLogic.Sample s4 = tr.sample(HudLogic.pack(130, 0, HudLogic.MODE_DMABUF, HudLogic.MODE_NONE, gpuFastFlags), 3000L);
        check(s4 != null, "re-active sample non-null");
        checkEq(60, s4.fps, "re-active seeds immediately at 60 FPS");

        // Low frame rate clamps to >= 1 FPS when effFrames > 0 (e.g. 1 frame in 4000ms -> raw 0.25 -> 1 FPS)
        HudLogic.Tracker slowTr = new HudLogic.Tracker();
        slowTr.sample(HudLogic.pack(0, 0, HudLogic.MODE_DMABUF, HudLogic.MODE_NONE, gpuFastFlags), 1000L);
        HudLogic.Sample slowS = slowTr.sample(HudLogic.pack(1, 0, HudLogic.MODE_DMABUF, HudLogic.MODE_NONE, gpuFastFlags), 5000L);
        check(slowS != null && slowS.fps == 1 && !slowS.idle, "sub-1Hz active clamps to 1 FPS");

        // Suspend gap (> 5000ms) -> resets baseline to new epoch & reports 0 FPS
        HudLogic.Sample sSusp = tr.sample(HudLogic.pack(999, 0, HudLogic.MODE_DMABUF, HudLogic.MODE_NONE, gpuFastFlags), 9000L);
        check(sSusp != null, "suspend sample non-null");
        checkEq(0, sSusp.fps, "dt > 5000ms returns 0 FPS");
        check(sSusp.idle, "dt > 5000ms is idle");
        // Next tick 500ms later computes FPS from new baseline (999 -> 1029 = 30 frames / 0.5s = 60 FPS)
        HudLogic.Sample sAfterSusp = tr.sample(HudLogic.pack(1029, 0, HudLogic.MODE_DMABUF, HudLogic.MODE_NONE, gpuFastFlags), 9500L);
        check(sAfterSusp != null && sAfterSusp.fps == 60, "tick after suspend uses reset baseline");

        // 24-bit wraparound inside Tracker
        HudLogic.Tracker wrapTr = new HudLogic.Tracker();
        wrapTr.sample(HudLogic.pack(0xFFFFF0, 0, HudLogic.MODE_DMABUF, HudLogic.MODE_NONE, gpuFastFlags), 1000L);
        HudLogic.Sample wrapS = wrapTr.sample(HudLogic.pack(14, 0, HudLogic.MODE_DMABUF, HudLogic.MODE_NONE, gpuFastFlags), 1500L);
        // delta = (14 - 0xFFFFF0) & 0xFFFFFF = 30 frames in 500ms -> 60 FPS
        check(wrapS != null && wrapS.fps == 60, "24-bit wraparound FPS == 60");

        // Invalid sample (0L) resets tracker so next valid sample is warmup (-- FPS)
        check(tr.sample(0L, 10000L) == null, "invalid 0L resets tracker");
        HudLogic.Sample sRewarm = tr.sample(HudLogic.pack(5, 0, HudLogic.MODE_NONE, HudLogic.MODE_NONE, gpuFastFlags), 10500L);
        check(sRewarm != null && sRewarm.fps == -1, "post-reset valid sample is warmup (-- FPS)");

        /* 4. max(dTop, dSub) & hybrid subsurface precedence */
        HudLogic.Tracker hyb = new HudLogic.Tracker();
        long hybFlags = gpuFastFlags | HudLogic.FLAG_SUB_ACTIVE;
        hyb.sample(HudLogic.pack(100, 200, HudLogic.MODE_SC_SHM, HudLogic.MODE_DMABUF, hybFlags), 1000L);
        // Case A: equal frames (dTop=30, dSub=30), subMode==DMABUF beats topMode==SC_SHM
        HudLogic.Sample h1 = hyb.sample(HudLogic.pack(130, 230, HudLogic.MODE_SC_SHM, HudLogic.MODE_DMABUF, hybFlags), 1500L);
        check(h1 != null, "hybrid equal sample");
        checkEq(60, h1.fps, "hybrid max(30, 30) = 60 FPS");
        checkEq(HudLogic.MODE_DMABUF, h1.effectiveMode, "dmabuf subsurface beats shm toplevel on tie");
        checkEq(HudLogic.TONE_GPU_FAST, h1.tone, "hybrid dmabuf tone");

        // Case B: dSub > dTop (dTop=2, dSub=60) -> max=60 -> 120 FPS (EMA from 60 -> 90), subMode wins
        HudLogic.Sample h2 = hyb.sample(HudLogic.pack(132, 290, HudLogic.MODE_SC_SHM, HudLogic.MODE_DMABUF, hybFlags), 2000L);
        check(h2 != null && h2.fps == 90 && h2.effectiveMode == HudLogic.MODE_DMABUF, "subsurface faster drives max FPS");

        // Case C: subsurface stops (dSub=0), toplevel SHM animates (dTop=30) -> switches cleanly to SC_SHM
        HudLogic.Sample h3 = hyb.sample(HudLogic.pack(162, 290, HudLogic.MODE_SC_SHM, HudLogic.MODE_DMABUF, hybFlags), 2500L);
        check(h3 != null && h3.effectiveMode == HudLogic.MODE_SC_SHM && h3.tone == HudLogic.TONE_SHM,
            "active toplevel SHM takes over when dmabuf subsurface is idle");
        checkEq("Turnip · shm · 75 FPS", HudLogic.formatBadge(h3), "Turnip shm badge");

        // Case D: dmabuf toplevel faster (dTop=30) vs SHM subsurface slower (dSub=5) -> dmabuf toplevel wins
        HudLogic.Tracker topWin = new HudLogic.Tracker();
        topWin.sample(HudLogic.pack(0, 0, HudLogic.MODE_DMABUF, HudLogic.MODE_SC_SHM, hybFlags), 1000L);
        HudLogic.Sample tw1 = topWin.sample(HudLogic.pack(30, 5, HudLogic.MODE_DMABUF, HudLogic.MODE_SC_SHM, hybFlags), 1500L);
        check(tw1 != null && tw1.fps == 60 && tw1.effectiveMode == HudLogic.MODE_DMABUF,
            "dmabuf toplevel beats slower shm subsurface");

        // Case E: idle toplevel (dTop=0) + active SHM subsurface (dSub=15) -> SC_SHM wins
        HudLogic.Tracker subOnly = new HudLogic.Tracker();
        subOnly.sample(HudLogic.pack(10, 0, HudLogic.MODE_DMABUF, HudLogic.MODE_SC_SHM, hybFlags), 1000L);
        HudLogic.Sample so1 = subOnly.sample(HudLogic.pack(10, 15, HudLogic.MODE_DMABUF, HudLogic.MODE_SC_SHM, hybFlags), 1500L);
        check(so1 != null && so1.fps == 30 && so1.effectiveMode == HudLogic.MODE_SC_SHM,
            "active shm subsurface wins when dmabuf toplevel is idle");

        /* 5. All badge strings & tone classifications */
        // 5a. Turnip · dmabuf (poll) · 60 FPS -> TONE_GPU_WARN
        long pollFlags = HudLogic.FLAG_GPU_AVAILABLE | HudLogic.FLAG_SYNC_FD_CAP
            | HudLogic.FLAG_SYNC_POLL_FB | HudLogic.FLAG_HAS_SC;
        HudLogic.Tracker tPoll = new HudLogic.Tracker();
        tPoll.sample(HudLogic.pack(0, 0, HudLogic.MODE_DMABUF, HudLogic.MODE_NONE, pollFlags), 1000L);
        HudLogic.Sample sPoll = tPoll.sample(HudLogic.pack(30, 0, HudLogic.MODE_DMABUF, HudLogic.MODE_NONE, pollFlags), 1500L);
        checkEq("Turnip · dmabuf (poll) · 60 FPS", HudLogic.formatBadge(sPoll), "poll fallback badge");
        checkEq(HudLogic.TONE_GPU_WARN, sPoll.tone, "poll fallback tone is WARN");

        // 5b. Turnip · dmabuf (sync) · 60 FPS -> TONE_GPU_WARN
        long syncFlags = HudLogic.FLAG_GPU_AVAILABLE | HudLogic.FLAG_HAS_SC;
        HudLogic.Tracker tSync = new HudLogic.Tracker();
        tSync.sample(HudLogic.pack(0, 0, HudLogic.MODE_DMABUF, HudLogic.MODE_NONE, syncFlags), 1000L);
        HudLogic.Sample sSync = tSync.sample(HudLogic.pack(30, 0, HudLogic.MODE_DMABUF, HudLogic.MODE_NONE, syncFlags), 1500L);
        checkEq("Turnip · dmabuf (sync) · 60 FPS", HudLogic.formatBadge(sSync), "sync fence badge");
        checkEq(HudLogic.TONE_GPU_WARN, sSync.tone, "sync fence tone is WARN");

        // 5c. Turnip · shm · 60 FPS -> TONE_SHM
        HudLogic.Tracker tGpuShm = new HudLogic.Tracker();
        tGpuShm.sample(HudLogic.pack(0, 0, HudLogic.MODE_SC_SHM, HudLogic.MODE_NONE, gpuFastFlags), 1000L);
        HudLogic.Sample sGpuShm = tGpuShm.sample(HudLogic.pack(30, 0, HudLogic.MODE_SC_SHM, HudLogic.MODE_NONE, gpuFastFlags), 1500L);
        checkEq("Turnip · shm · 60 FPS", HudLogic.formatBadge(sGpuShm), "Turnip shm badge");
        checkEq(HudLogic.TONE_SHM, sGpuShm.tone, "Turnip shm tone is SHM");

        // 5d. wl_shm · 30 FPS (no Turnip, has ASurfaceControl) -> TONE_SHM
        long scShmFlags = HudLogic.FLAG_HAS_SC;
        HudLogic.Tracker tShm = new HudLogic.Tracker();
        tShm.sample(HudLogic.pack(0, 0, HudLogic.MODE_SC_SHM, HudLogic.MODE_NONE, scShmFlags), 1000L);
        HudLogic.Sample sShm = tShm.sample(HudLogic.pack(15, 0, HudLogic.MODE_SC_SHM, HudLogic.MODE_NONE, scShmFlags), 1500L);
        checkEq("wl_shm · 30 FPS", HudLogic.formatBadge(sShm), "wl_shm badge");
        checkEq(HudLogic.TONE_SHM, sShm.tone, "wl_shm tone");

        // 5e. Warmup without Turnip (API 29+ ASurfaceControl)
        HudLogic.Tracker tNoGpuWarm = new HudLogic.Tracker();
        HudLogic.Sample sWarmSc = tNoGpuWarm.sample(HudLogic.pack(0, 0, HudLogic.MODE_NONE, HudLogic.MODE_NONE, scShmFlags), 1000L);
        checkEq("wl_shm · -- FPS", HudLogic.formatBadge(sWarmSc), "no-GPU SC warmup badge");

        // 5f. formatBadge(null) safety
        checkEq("", HudLogic.formatBadge(null), "formatBadge(null) empty");

        /* 5g. Multi-driver bit 59..61 decoding (F2) */
        long panvkFlags = gpuFastFlags | HudLogic.packDriverMode(HudLogic.DRIVER_MODE_PANVK);
        long sysvkFlags = gpuFastFlags | HudLogic.packDriverMode(HudLogic.DRIVER_MODE_SYSVK);
        long venusFlags = gpuFastFlags | HudLogic.packDriverMode(HudLogic.DRIVER_MODE_EXT_AHB);
        long icdFlags   = gpuFastFlags | HudLogic.packDriverMode(HudLogic.DRIVER_MODE_ICD_EXT);
        long packedPanvk = HudLogic.pack(10, 0, HudLogic.MODE_DMABUF, HudLogic.MODE_NONE, panvkFlags);
        check(packedPanvk > 0L, "driverMode packed in bits 59..61 keeps sign bit 63 clear");
        checkEq(HudLogic.DRIVER_MODE_PANVK, HudLogic.driverMode(packedPanvk), "driverMode unpacks PanVK");
        checkEq("Turnip", HudLogic.driverLabel(HudLogic.DRIVER_MODE_NONE, true), "compat avail&&mode=0 -> Turnip");
        checkEq("Turnip", HudLogic.driverLabel(HudLogic.DRIVER_MODE_TURNIP, true), "mode=1 -> Turnip");
        checkEq("PanVK", HudLogic.driverLabel(HudLogic.DRIVER_MODE_PANVK, true), "mode=2 -> PanVK");
        checkEq("Vulkan", HudLogic.driverLabel(HudLogic.DRIVER_MODE_SYSVK, true), "mode=3 -> Vulkan");
        checkEq("Venus", HudLogic.driverLabel(HudLogic.DRIVER_MODE_EXT_AHB, true), "mode=4 -> Venus");
        checkEq("ICD", HudLogic.driverLabel(HudLogic.DRIVER_MODE_ICD_EXT, true), "mode=5 -> ICD");
        checkEq("wl_shm", HudLogic.driverLabel(HudLogic.DRIVER_MODE_PANVK, false), "unavailable -> wl_shm");

        HudLogic.Tracker tPanvk = new HudLogic.Tracker();
        tPanvk.sample(HudLogic.pack(0, 0, HudLogic.MODE_DMABUF, HudLogic.MODE_NONE, panvkFlags), 1000L);
        HudLogic.Sample sPanvk = tPanvk.sample(HudLogic.pack(30, 0, HudLogic.MODE_DMABUF, HudLogic.MODE_NONE, panvkFlags), 1500L);
        checkEq("PanVK · dmabuf · 60 FPS", HudLogic.formatBadge(sPanvk), "PanVK dmabuf HUD badge");

        HudLogic.Tracker tSysVk = new HudLogic.Tracker();
        tSysVk.sample(HudLogic.pack(0, 0, HudLogic.MODE_DMABUF, HudLogic.MODE_NONE, sysvkFlags), 1000L);
        HudLogic.Sample sSysVk = tSysVk.sample(HudLogic.pack(30, 0, HudLogic.MODE_DMABUF, HudLogic.MODE_NONE, sysvkFlags), 1500L);
        checkEq("Vulkan · dmabuf · 60 FPS", HudLogic.formatBadge(sSysVk), "System Vulkan dmabuf HUD badge");

        HudLogic.Tracker tVenus = new HudLogic.Tracker();
        tVenus.sample(HudLogic.pack(0, 0, HudLogic.MODE_DMABUF, HudLogic.MODE_NONE, venusFlags), 1000L);
        HudLogic.Sample sVenus = tVenus.sample(HudLogic.pack(30, 0, HudLogic.MODE_DMABUF, HudLogic.MODE_NONE, venusFlags), 1500L);
        checkEq("Venus · dmabuf · 60 FPS", HudLogic.formatBadge(sVenus), "Venus dmabuf HUD badge");

        HudLogic.Tracker tIcd = new HudLogic.Tracker();
        tIcd.sample(HudLogic.pack(0, 0, HudLogic.MODE_SC_SHM, HudLogic.MODE_NONE, icdFlags), 1000L);
        HudLogic.Sample sIcd = tIcd.sample(HudLogic.pack(30, 0, HudLogic.MODE_SC_SHM, HudLogic.MODE_NONE, icdFlags), 1500L);
        checkEq("ICD · shm · 60 FPS", HudLogic.formatBadge(sIcd), "ICD shm HUD badge");

        /* 6. normalizePosition */
        checkEq(HudLogic.POS_TOP_END, HudLogic.normalizePosition(null), "null -> top_end");
        checkEq(HudLogic.POS_TOP_END, HudLogic.normalizePosition(""), "empty -> top_end");
        checkEq(HudLogic.POS_TOP_END, HudLogic.normalizePosition("top_end"), "top_end preserved");
        checkEq(HudLogic.POS_TOP_START, HudLogic.normalizePosition("top_start"), "top_start preserved");
        checkEq(HudLogic.POS_TOP_END, HudLogic.normalizePosition("bottom_left"), "unknown -> top_end");

        System.out.println("HudLogicTest: " + passed + " checks passed");
    }
}
