package today.honkai.oronix.platform;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.Application;
import android.app.ApplicationExitInfo;
import android.content.Context;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;
import android.widget.Toast;
import java.io.FileInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import today.honkai.oronix.I18n;
import today.honkai.oronix.PtyBridge;
import today.honkai.oronix.S;
import today.honkai.oronix.core.AppLogStore;
import today.honkai.oronix.core.PrefsStore;
import today.honkai.oronix.core.SystemSettingsIntents;
import today.honkai.oronix.distro.InstanceStore;

/**
 * Android runtime telemetry & state for rc=137 SIGKILL diagnosis, previous-exit post-mortem,
 * user-stop suppression, and pending post-delete GC prompt coordination.
 */
public final class ReliabilityMonitor {
    private ReliabilityMonitor() {}

    private static final String TAG = "Oronix.Reliability";
    private static final String KEY_LAST_SEEN_APP_EXIT_TS = "last_seen_app_exit_ts";

    /* Numeric ComponentCallbacks2 trim levels to avoid SDK 34+ deprecation warnings. */
    static final int TRIM_RUNNING_CRITICAL = 15;
    static final int TRIM_MODERATE = 60;
    public static final int TRIM_COMPLETE = 80;

    private static final int RING_SIZE = 16;
    private static final long WINDOW_MS = 30_000L;
    private static final long SAMPLE_INTERVAL_MS = 2_000L;
    private static final long USER_KILL_TTL_MS = 10_000L;
    private static final long POSTMORTEM_MAX_AGE_MS = 24L * 3600_000L;
    private static final int POSTMORTEM_QUERY_LIMIT = 10;
    private static final long HEAVY_WARN_COOLDOWN_MS = 60_000L;

    public static final class Incident {
        final long id;
        final long timestampMs;
        final String sourceLabel;
        final String instanceId;
        final int exitCode;
        final boolean wasSignaled;
        public final ReliabilityLogic.Diagnosis diagnosis;
        public final ReliabilityLogic.AppExitHint appExitHint;
        final String detailNote;

        Incident(long id, long timestampMs, String sourceLabel, String instanceId,
                 int exitCode, boolean wasSignaled, ReliabilityLogic.Diagnosis diagnosis,
                 ReliabilityLogic.AppExitHint appExitHint, String detailNote) {
            this.id = id;
            this.timestampMs = timestampMs;
            this.sourceLabel = sourceLabel != null ? sourceLabel : "";
            this.instanceId = instanceId != null ? instanceId : "";
            this.exitCode = exitCode;
            this.wasSignaled = wasSignaled;
            this.diagnosis = diagnosis;
            this.appExitHint = appExitHint != null ? appExitHint : ReliabilityLogic.AppExitHint.NONE;
            this.detailNote = detailNote != null ? detailNote : "";
        }

        boolean isAppPostMortem() {
            return appExitHint != ReliabilityLogic.AppExitHint.NONE;
        }
    }

    private static final class MemSnapshot {
        final long availBytes;
        final long totalBytes;
        final long lowMemThresholdBytes;
        final boolean amLowMemory;

        MemSnapshot(long availBytes, long totalBytes, long lowMemThresholdBytes, boolean amLowMemory) {
            this.availBytes = availBytes;
            this.totalBytes = totalBytes;
            this.lowMemThresholdBytes = lowMemThresholdBytes;
            this.amLowMemory = amLowMemory;
        }
    }

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final Object SAMPLE_LOCK = new Object();
    private static final Object USER_KILL_LOCK = new Object();
    private static final AtomicBoolean INITIALIZED = new AtomicBoolean(false);
    private static final AtomicBoolean PREVIOUS_EXIT_CHECKED = new AtomicBoolean(false);
    private static final AtomicBoolean SAMPLING_ASYNC = new AtomicBoolean(false);
    private static final AtomicInteger STARTED_ACTIVITIES = new AtomicInteger(0);
    private static final AtomicLong INCIDENT_SEQ = new AtomicLong(1L);
    private static final AtomicReference<Incident> LATEST_INCIDENT = new AtomicReference<>(null);
    private static final AtomicReference<ReliabilityLogic.ComputeStatus> LATEST_COMPUTE_HEALTH =
        new AtomicReference<>(null);
    private static final AtomicLong LAST_HEAVY_WARN_MS = new AtomicLong(0L);
    private static final AtomicReference<String> PENDING_POST_DELETE_GC = new AtomicReference<>(null);
    private static final CopyOnWriteArrayList<Consumer<Incident>> LISTENERS = new CopyOnWriteArrayList<>();

    private static final long[] RING_MONO_MS = new long[RING_SIZE];
    private static final int[] RING_PROCS = new int[RING_SIZE];
    private static final long[] RING_AVAIL_BYTES = new long[RING_SIZE];
    private static int ringHead = 0;
    private static long lastSampleMs = 0L;
    private static volatile long lastTrimCriticalMs = 0L;
    private static volatile Context appContext;

    private static final Map<Integer, Long> USER_KILLED_PIDS = new HashMap<>();

    public static void init(Application app) {
        if (app == null) return;
        appContext = app.getApplicationContext();
        if (!INITIALIZED.compareAndSet(false, true)) return;
        app.registerActivityLifecycleCallbacks(new Application.ActivityLifecycleCallbacks() {
            @Override public void onActivityCreated(Activity a, Bundle b) {}
            @Override public void onActivityStarted(Activity a) {
                STARTED_ACTIVITIES.incrementAndGet();
            }
            @Override public void onActivityResumed(Activity a) {}
            @Override public void onActivityPaused(Activity a) {}
            @Override public void onActivityStopped(Activity a) {
                int cur;
                do {
                    cur = STARTED_ACTIVITIES.get();
                } while (cur > 0 && !STARTED_ACTIVITIES.compareAndSet(cur, cur - 1));
            }
            @Override public void onActivitySaveInstanceState(Activity a, Bundle b) {}
            @Override public void onActivityDestroyed(Activity a) {}
        });
    }

    public static void onMemoryTrim(int level) {
        if (level == TRIM_RUNNING_CRITICAL || level >= TRIM_MODERATE) {
            lastTrimCriticalMs = SystemClock.elapsedRealtime();
        }
    }

    static boolean isRecentTrimCritical() {
        long ts = lastTrimCriticalMs;
        return ts > 0L && (SystemClock.elapsedRealtime() - ts) <= WINDOW_MS;
    }

    public static void addIncidentListener(Consumer<Incident> l) {
        if (l != null) LISTENERS.addIfAbsent(l);
    }

    public static void removeIncidentListener(Consumer<Incident> l) {
        if (l != null) LISTENERS.remove(l);
    }

    static Incident latestIncident() {
        return LATEST_INCIDENT.get();
    }

    public static Incident findRecentIncident(String instanceId, long maxAgeMs) {
        Incident inc = LATEST_INCIDENT.get();
        if (inc == null || inc.isAppPostMortem()) return null;
        if (maxAgeMs > 0L && (System.currentTimeMillis() - inc.timestampMs) > maxAgeMs) return null;
        if (instanceId != null && !instanceId.isEmpty() && !inc.instanceId.isEmpty()
                && !instanceId.equals(inc.instanceId)) {
            return null;
        }
        return inc;
    }

    static void acknowledgeIncident(long incidentId) {
        Incident cur = LATEST_INCIDENT.get();
        if (cur != null && cur.id == incidentId) {
            LATEST_INCIDENT.compareAndSet(cur, null);
        }
    }

    static void dismissIncident() {
        LATEST_INCIDENT.set(null);
    }

    public static void markUserKilledPid(int pid) {
        if (pid <= 0) return;
        long now = SystemClock.elapsedRealtime();
        synchronized (USER_KILL_LOCK) {
            pruneUserKilledLocked(now);
            USER_KILLED_PIDS.put(pid, now);
        }
    }

    public static boolean wasRecentlyUserKilled(int pid) {
        if (pid <= 0) return false;
        long now = SystemClock.elapsedRealtime();
        synchronized (USER_KILL_LOCK) {
            pruneUserKilledLocked(now);
            Long ts = USER_KILLED_PIDS.get(pid);
            return ts != null && (now - ts) <= USER_KILL_TTL_MS;
        }
    }

    private static void pruneUserKilledLocked(long now) {
        if (USER_KILLED_PIDS.isEmpty()) return;
        for (Iterator<Map.Entry<Integer, Long>> it = USER_KILLED_PIDS.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<Integer, Long> e = it.next();
            if ((now - e.getValue()) > USER_KILL_TTL_MS) it.remove();
        }
    }

    public static void sampleIfStale(Context ctx) {
        Context c = ctx != null ? ctx.getApplicationContext() : appContext;
        if (c == null) return;
        long now = SystemClock.elapsedRealtime();
        synchronized (SAMPLE_LOCK) {
            if (lastSampleMs > 0L && (now - lastSampleMs) < SAMPLE_INTERVAL_MS) return;
            lastSampleMs = now;
        }
        int procs = safeCountChildProcs();
        MemSnapshot mem = readMemSnapshot(c);
        recordRingSample(now, procs, mem.availBytes);
    }

    static void sampleIfStaleAsync(Context ctx) {
        Context c = ctx != null ? ctx.getApplicationContext() : appContext;
        if (c == null) return;
        long now = SystemClock.elapsedRealtime();
        synchronized (SAMPLE_LOCK) {
            if (lastSampleMs > 0L && (now - lastSampleMs) < SAMPLE_INTERVAL_MS) return;
        }
        if (!SAMPLING_ASYNC.compareAndSet(false, true)) return;
        Thread t = new Thread(() -> {
            try {
                sampleIfStale(c);
            } finally {
                SAMPLING_ASYNC.set(false);
            }
        }, "RelSample");
        t.setDaemon(true);
        t.start();
    }

    private static void recordRingSample(long nowMonoMs, int procs, long availBytes) {
        synchronized (SAMPLE_LOCK) {
            RING_MONO_MS[ringHead] = nowMonoMs;
            RING_PROCS[ringHead] = procs;
            RING_AVAIL_BYTES[ringHead] = availBytes;
            ringHead = (ringHead + 1) % RING_SIZE;
            if (nowMonoMs > lastSampleMs) lastSampleMs = nowMonoMs;
        }
    }

    static int currentChildProcessCount() {
        return safeCountChildProcs();
    }

    static int latestChildProcessCount() {
        synchronized (SAMPLE_LOCK) {
            int idx = (ringHead + RING_SIZE - 1) % RING_SIZE;
            return RING_MONO_MS[idx] > 0L ? RING_PROCS[idx] : -1;
        }
    }

    static void sampleChildProcessCountAsync(Context ctx, BiConsumer<Integer, Integer> onResult) {
        if (onResult == null) return;
        Context c = ctx != null ? ctx.getApplicationContext() : appContext;
        Thread t = new Thread(() -> {
            int procs = safeCountChildProcs();
            long now = SystemClock.elapsedRealtime();
            MemSnapshot mem = readMemSnapshot(c);
            recordRingSample(now, procs, mem.availBytes);
            int peak = Math.max(procs, recentPeakChildProcs());
            MAIN.post(() -> onResult.accept(procs, peak));
        }, "RelProcCount");
        t.setDaemon(true);
        t.start();
    }

    static int recentPeakChildProcs() {
        long now = SystemClock.elapsedRealtime();
        int peak = -1;
        synchronized (SAMPLE_LOCK) {
            for (int i = 0; i < RING_SIZE; i++) {
                if (RING_MONO_MS[i] > 0L && (now - RING_MONO_MS[i]) <= WINDOW_MS && RING_PROCS[i] > peak) {
                    peak = RING_PROCS[i];
                }
            }
        }
        return peak;
    }

    private static long recentMinAvailBytes() {
        long now = SystemClock.elapsedRealtime();
        long min = -1L;
        synchronized (SAMPLE_LOCK) {
            for (int i = 0; i < RING_SIZE; i++) {
                long av = RING_AVAIL_BYTES[i];
                if (RING_MONO_MS[i] > 0L && (now - RING_MONO_MS[i]) <= WINDOW_MS && av > 0L) {
                    if (min < 0L || av < min) min = av;
                }
            }
        }
        return min;
    }

    static int readThermalStatus(Context ctx) {
        Context c = ctx != null ? ctx.getApplicationContext() : appContext;
        if (c == null) return ReliabilityLogic.THERMAL_UNKNOWN;
        try {
            PowerManager pm = (PowerManager) c.getSystemService(Context.POWER_SERVICE);
            return pm != null ? pm.getCurrentThermalStatus() : ReliabilityLogic.THERMAL_UNKNOWN;
        } catch (Throwable ignored) {
            return ReliabilityLogic.THERMAL_UNKNOWN;
        }
    }

    public static ReliabilityLogic.ComputeStatus sampleComputeHealth(Context ctx) {
        Context c = ctx != null ? ctx.getApplicationContext() : appContext;
        MemSnapshot mem = readMemSnapshot(c);
        int thermal = readThermalStatus(c);
        ReliabilityLogic.ComputeStatus st = ReliabilityLogic.classifyComputeHealth(
            thermal, mem.availBytes, mem.totalBytes, mem.lowMemThresholdBytes, mem.amLowMemory);
        LATEST_COMPUTE_HEALTH.set(st);
        return st;
    }

    static ReliabilityLogic.ComputeStatus latestComputeHealth() {
        return LATEST_COMPUTE_HEALTH.get();
    }

    static void maybeWarnHeavyWorkload(Context ctx) {
        Context c = ctx != null ? ctx.getApplicationContext() : appContext;
        if (c == null) return;
        ReliabilityLogic.ComputeStatus st = sampleComputeHealth(c);
        if (st == null || !st.shouldWarn()) return;
        long now = SystemClock.elapsedRealtime();
        long prev = LAST_HEAVY_WARN_MS.get();
        if (prev > 0L && (now - prev) < HEAVY_WARN_COOLDOWN_MS) return;
        if (!LAST_HEAVY_WARN_MS.compareAndSet(prev, now)) return;

        final String msg;
        if (st.lowRam && st.thermalThrottling) {
            String free = st.availMemBytes > 0L ? InstanceStore.formatBytes(st.availMemBytes) : "?";
            msg = I18n.t(S.rel_warn_low_ram_and_thermal, free);
        } else if (st.lowRam) {
            String free = st.availMemBytes > 0L ? InstanceStore.formatBytes(st.availMemBytes) : "?";
            msg = I18n.t(S.rel_warn_low_ram, free);
        } else {
            msg = I18n.t(S.rel_warn_thermal_throttling);
        }
        MAIN.post(() -> {
            try {
                Toast.makeText(c, msg, Toast.LENGTH_LONG).show();
            } catch (Throwable ignored) {}
        });
    }

    static int readPhantomMonitorSetting(Context ctx) {
        Context c = ctx != null ? ctx.getApplicationContext() : appContext;
        if (c == null || Build.VERSION.SDK_INT < 32) {
            return ReliabilityLogic.PHANTOM_SETTING_UNKNOWN;
        }
        final String globalRaw;
        try {
            globalRaw = Settings.Global.getString(
                c.getContentResolver(), ReliabilityLogic.PHANTOM_SETTING_KEY);
        } catch (Throwable ignored) {
            return ReliabilityLogic.PHANTOM_SETTING_UNKNOWN;
        }
        String propRaw = null;
        if (globalRaw == null || globalRaw.trim().isEmpty()) {
            try {
                propRaw = PtyBridge.getSystemProperty(ReliabilityLogic.PHANTOM_FFLAG_PROP_KEY);
            } catch (Throwable ignored) {
                propRaw = null;
            }
        }
        return ReliabilityLogic.resolvePhantomMonitorSetting(Build.VERSION.SDK_INT, globalRaw, propRaw);
    }

    static boolean isDeveloperOptionsEnabled(Context ctx) {
        Context c = ctx != null ? ctx.getApplicationContext() : appContext;
        if (c == null) return false;
        try {
            return Settings.Global.getInt(
                c.getContentResolver(), Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0) != 0;
        } catch (Throwable ignored) {
            return false;
        }
    }

    static boolean isAppInBackground(Context ctx) {
        if (INITIALIZED.get()) {
            return STARTED_ACTIVITIES.get() <= 0;
        }
        try {
            ActivityManager.RunningAppProcessInfo info = new ActivityManager.RunningAppProcessInfo();
            ActivityManager.getMyMemoryState(info);
            return info.importance != ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
                && info.importance != ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static Incident recordSigkill(Context ctx, String sourceLabel, String instanceId,
                                  long detailedWait, boolean interactiveShell,
                                  boolean userInitiated, String outputTail) {
        Context c = ctx != null ? ctx.getApplicationContext() : appContext;
        int exitCode = PtyBridge.exitCodeOf(detailedWait);
        boolean wasSignaled = PtyBridge.wasSignaled(detailedWait);

        long nowMono = SystemClock.elapsedRealtime();
        int curProcs = safeCountChildProcs();
        int peakRecentProcs = recentPeakChildProcs();
        MemSnapshot mem = readMemSnapshot(c);
        long minRecentAvail = recentMinAvailBytes();
        recordRingSample(nowMono, curProcs, mem.availBytes);

        boolean bg = isAppInBackground(c);
        boolean batteryIgnored = c != null && SystemSettingsIntents.isIgnoringBatteryOptimizations(c);
        int phantomSetting = readPhantomMonitorSetting(c);
        boolean trimCrit = isRecentTrimCritical();

        ReliabilityLogic.KillContext kc = ReliabilityLogic.KillContext.builder()
            .sdkInt(Build.VERSION.SDK_INT)
            .exitCode(exitCode)
            .wasSignaled(wasSignaled)
            .interactiveShell(interactiveShell)
            .userInitiated(userInitiated)
            .appInBackground(bg)
            .batteryOptIgnored(batteryIgnored)
            .phantomMonitorSetting(phantomSetting)
            .currentChildProcs(curProcs)
            .peakChildProcsRecent(peakRecentProcs)
            .availMemBytes(mem.availBytes)
            .minAvailMemRecentBytes(minRecentAvail)
            .totalMemBytes(mem.totalBytes)
            .lowMemThresholdBytes(mem.lowMemThresholdBytes)
            .amLowMemory(mem.amLowMemory)
            .recentTrimCritical(trimCrit)
            .outputTail(outputTail)
            .build();

        ReliabilityLogic.Diagnosis diag = ReliabilityLogic.diagnoseSigkill(kc);
        String cleanLabel = (sourceLabel != null && !sourceLabel.isEmpty()) ? sourceLabel : "guest";
        String cleanInst = instanceId != null ? instanceId : "";
        String note = trimNote(outputTail, 400);

        String logLine = "rc=" + exitCode + " (" + (wasSignaled ? "SIGKILL" : "exit")
            + ") source=" + cleanLabel + " verdict=" + diag.verdict
            + " (" + diag.confidence + ") · " + diag.telemetrySummary;
        Log.w(TAG, logLine);
        AppLogStore.append(cleanInst, AppLogStore.CAT_EVENT, "reliability", logLine);

        Incident inc = new Incident(
            INCIDENT_SEQ.getAndIncrement(),
            System.currentTimeMillis(),
            cleanLabel,
            cleanInst,
            exitCode,
            wasSignaled,
            diag,
            ReliabilityLogic.AppExitHint.NONE,
            note);

        if (diag.verdict != ReliabilityLogic.Verdict.USER_STOPPED) {
            LATEST_INCIDENT.set(inc);
            notifyListeners(inc);
        }
        return inc;
    }

    public static void inspectPreviousAppExit(Context ctx) {
        if (ctx == null || Build.VERSION.SDK_INT < 30) return;
        if (!PREVIOUS_EXIT_CHECKED.compareAndSet(false, true)) return;
        Context app = ctx.getApplicationContext();
        try {
            ActivityManager am = (ActivityManager) app.getSystemService(Context.ACTIVITY_SERVICE);
            if (am == null) return;
            List<ApplicationExitInfo> reasons = am.getHistoricalProcessExitReasons(
                app.getPackageName(), 0, POSTMORTEM_QUERY_LIMIT);
            if (reasons == null || reasons.isEmpty()) return;

            List<ReliabilityLogic.AppExitRecord> records = new ArrayList<>(reasons.size());
            for (ApplicationExitInfo info : reasons) {
                if (info == null) continue;
                records.add(new ReliabilityLogic.AppExitRecord(
                    info.getProcessName(),
                    info.getTimestamp(),
                    info.getReason(),
                    info.getStatus(),
                    info.getDescription()));
            }
            if (records.isEmpty()) return;

            long lastSeen = PrefsStore.prefs(app).getLong(KEY_LAST_SEEN_APP_EXIT_TS, 0L);
            long now = System.currentTimeMillis();
            ReliabilityLogic.AppExitSelection selection = ReliabilityLogic.selectPreviousAppExit(
                records, app.getPackageName(), lastSeen, now, POSTMORTEM_MAX_AGE_MS);
            if (selection.newestMainExitTs > lastSeen) {
                PrefsStore.prefs(app).edit().putLong(KEY_LAST_SEEN_APP_EXIT_TS, selection.newestMainExitTs).apply();
            }
            if (selection.selectedRecord == null || selection.hint == ReliabilityLogic.AppExitHint.NONE) {
                return;
            }

            ReliabilityLogic.AppExitRecord chosen = selection.selectedRecord;
            ReliabilityLogic.AppExitHint hint = selection.hint;
            int reason = chosen.reason;
            int status = chosen.status;
            long ts = chosen.timestamp;
            String desc = chosen.description;

            boolean batteryIgnored = SystemSettingsIntents.isIgnoringBatteryOptimizations(app);
            int phantomSetting = readPhantomMonitorSetting(app);
            MemSnapshot mem = readMemSnapshot(app);
            ReliabilityLogic.Diagnosis diag = ReliabilityLogic.buildAppExitDiagnosis(
                hint, reason, status, Build.VERSION.SDK_INT, phantomSetting, batteryIgnored,
                mem.availBytes, mem.totalBytes);

            boolean wasSignaled = reason == ReliabilityLogic.EXIT_REASON_SIGNALED;
            Incident inc = new Incident(
                INCIDENT_SEQ.getAndIncrement(),
                ts,
                I18n.t(S.rel_src_app_process),
                "",
                status,
                wasSignaled,
                diag,
                hint,
                trimNote(desc, 300));

            AppLogStore.append("", AppLogStore.CAT_EVENT, "reliability",
                "Previous app exit: hint=" + hint + " reason=" + reason + " status=" + status
                + (desc.isEmpty() ? "" : (" (" + desc + ")")));

            if (LATEST_INCIDENT.compareAndSet(null, inc)) {
                notifyListeners(inc);
            }
        } catch (Throwable t) {
            Log.w(TAG, "inspectPreviousAppExit failed: " + t.getMessage());
        }
    }

    public static void markPendingPostDeleteGc(String instanceName) {
        PENDING_POST_DELETE_GC.set(instanceName != null ? instanceName : "");
    }

    public static String consumePendingPostDeleteGc() {
        return PENDING_POST_DELETE_GC.getAndSet(null);
    }

    private static void notifyListeners(Incident inc) {
        if (LISTENERS.isEmpty()) return;
        MAIN.post(() -> {
            for (Consumer<Incident> l : LISTENERS) {
                try { l.accept(inc); } catch (Throwable ignored) {}
            }
        });
    }

    private static int safeCountChildProcs() {
        try {
            return PtyBridge.countLiveChildProcesses();
        } catch (Throwable ignored) {
            return -1;
        }
    }

    private static MemSnapshot readMemSnapshot(Context ctx) {
        long amAvail = -1L, amTotal = -1L, threshold = -1L;
        boolean amLow = false;
        if (ctx != null) {
            try {
                ActivityManager am = (ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
                if (am != null) {
                    ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
                    am.getMemoryInfo(mi);
                    amAvail = mi.availMem;
                    amTotal = mi.totalMem;
                    threshold = mi.threshold;
                    amLow = mi.lowMemory;
                }
            } catch (Throwable ignored) {}
        }

        ReliabilityLogic.MemInfo procMem = readProcMemInfo();
        long procAvail = procMem != null ? procMem.availableBytes() : -1L;
        long procTotal = procMem != null ? procMem.totalBytes() : -1L;

        long avail;
        if (amAvail > 0L && procAvail > 0L) avail = Math.min(amAvail, procAvail);
        else if (amAvail > 0L) avail = amAvail;
        else avail = procAvail;

        long total = amTotal > 0L ? amTotal : procTotal;
        return new MemSnapshot(avail, total, threshold, amLow);
    }

    private static ReliabilityLogic.MemInfo readProcMemInfo() {
        try (FileInputStream in = new FileInputStream("/proc/meminfo")) {
            byte[] buf = new byte[2048];
            int total = 0;
            while (total < buf.length) {
                int r = in.read(buf, total, buf.length - total);
                if (r <= 0) break;
                total += r;
            }
            if (total <= 0) return null;
            return ReliabilityLogic.parseMemInfoKb(new String(buf, 0, total, StandardCharsets.UTF_8));
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String trimNote(String raw, int maxLen) {
        if (raw == null || raw.isEmpty()) return "";
        String clean = ReliabilityLogic.stripAnsi(raw).trim();
        if (clean.length() <= maxLen) return clean;
        return clean.substring(clean.length() - maxLen).trim();
    }
}
