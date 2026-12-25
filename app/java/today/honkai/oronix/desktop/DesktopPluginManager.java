package today.honkai.oronix.desktop;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.res.Resources;
import android.os.Build;
import android.os.Looper;
import android.os.PatternMatcher;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import android.util.Log;
import dalvik.system.PathClassLoader;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import today.honkai.oronix.WaylandServer;
import today.honkai.oronix.core.AppLogStore;
import today.honkai.oronix.core.CompanionPackageVerifier;
import today.honkai.oronix.core.PrefsStore;
import today.honkai.oronix.desktop.spi.DesktopHost;
import today.honkai.oronix.desktop.spi.DesktopHostInfo;
import today.honkai.oronix.desktop.spi.DesktopPluginDescriptor;
import today.honkai.oronix.desktop.spi.DesktopPluginFactory;
import today.honkai.oronix.desktop.spi.DesktopSession;
import today.honkai.oronix.desktop.spi.DesktopSpiVersion;

/**
 * Manages the in-process {@link PathClassLoader} lifecycle, synchronous crash circuit breaker,
 * lazy {@code ACTION_PACKAGE_*} hot-reload/drain receiver, {@code (st_dev, st_ino)} SIGBUS
 * drift verification, and isolated {@code oronix_desktop_prefs} storage for the Oronix Desktop
 * plugin APK ({@value DesktopSpiVersion#PLUGIN_PACKAGE}).
 *
 * <p>Zero cold-start overhead: never scans plugins or registers broadcast receivers in
 * {@code OronixApp.onCreate()}, and {@link #onTrimMemory(int)} is a single volatile null-check
 * when no plugin is loaded.</p>
 */
public final class DesktopPluginManager {
    public static final String TAG = "OronixDesktop";

    public interface LifecycleListener {
        void onPluginUnloaded(long newSessionGen, boolean replacing, String reason);
        default void onPluginReloaded(long newSessionGen, LoadedPlugin plugin) {}
        default void onTrimMemory(int level) {}
    }

    public static final class LoadedPlugin {
        public final String packageName;
        public final long versionCode;
        public final long lastUpdateTime;
        public final String sourceDir;
        public final String dexPath;
        public final long statDev;
        public final long statIno;
        public final List<DesktopPluginVerifier.PinnedFile> pinnedFiles;
        public final String apkSha256;
        public final String fingerprint;
        public final DesktopPluginDescriptor descriptor;
        public final DesktopPluginFactory factory;
        private final PathClassLoader classLoader;
        private final ApplicationInfo applicationInfo;

        LoadedPlugin(
                DesktopPluginVerifier.VerificationResult vr,
                DesktopPluginDescriptor descriptor,
                DesktopPluginFactory factory,
                PathClassLoader classLoader) {
            this.packageName = vr.packageName;
            this.versionCode = vr.versionCode;
            this.lastUpdateTime = vr.lastUpdateTime;
            this.sourceDir = vr.sourceDir;
            this.dexPath = vr.dexPath;
            this.statDev = vr.statDev;
            this.statIno = vr.statIno;
            this.pinnedFiles = vr.pinnedFiles != null
                ? vr.pinnedFiles
                : Collections.emptyList();
            this.apkSha256 = vr.apkSha256;
            this.fingerprint = vr.fingerprint;
            this.descriptor = descriptor;
            this.factory = factory;
            this.classLoader = classLoader;
            this.applicationInfo = vr.applicationInfo;
        }

        public ClassLoader getClassLoader() {
            return classLoader;
        }

        /** On-demand plugin Android resources without creating any foreign LoadedApk ClassLoader. */
        public Resources getResources(Context ctx) {
            if (ctx == null || applicationInfo == null) return null;
            try {
                PackageManager pm = ctx.getApplicationContext().getPackageManager();
                return pm != null ? pm.getResourcesForApplication(applicationInfo) : null;
            } catch (Throwable ignored) {
                return null;
            }
        }
    }

    public static final class LoadResult {
        public final DesktopPluginLogic.DesktopPluginStatus status;
        public final String detail;
        public final LoadedPlugin plugin;

        private LoadResult(
                DesktopPluginLogic.DesktopPluginStatus status,
                String detail,
                LoadedPlugin plugin) {
            this.status = status;
            this.detail = detail != null ? detail : "";
            this.plugin = plugin;
        }

        public boolean isOk() {
            return status == DesktopPluginLogic.DesktopPluginStatus.OK && plugin != null;
        }

        static LoadResult ok(LoadedPlugin plugin) {
            return new LoadResult(DesktopPluginLogic.DesktopPluginStatus.OK, "", plugin);
        }

        static LoadResult failure(DesktopPluginLogic.DesktopPluginStatus status, String detail) {
            return new LoadResult(status, detail, null);
        }
    }

    private static final Object LOCK = new Object();
    private static final CopyOnWriteArrayList<LifecycleListener> LISTENERS =
        new CopyOnWriteArrayList<>();

    private static volatile LoadedPlugin activePlugin;
    private static volatile long sessionGenSeq = 0L;
    private static BroadcastReceiver packageReceiver;
    private static ExecutorService reloadExec;

    private DesktopPluginManager() {}

    public static long currentSessionGen() {
        return sessionGenSeq;
    }

    public static boolean isSessionGenActive(long gen) {
        return gen > 0L && gen == sessionGenSeq && activePlugin != null;
    }

    public static LoadedPlugin getLoadedPlugin() {
        return activePlugin;
    }

    public static void addLifecycleListener(LifecycleListener listener) {
        if (listener != null) LISTENERS.addIfAbsent(listener);
    }

    public static void removeLifecycleListener(LifecycleListener listener) {
        if (listener != null) LISTENERS.remove(listener);
    }

    /**
     * O(1) fast path invoked from {@code OronixApp.onTrimMemory} / {@code onLowMemory}:
     * performs a single volatile null-check with zero allocations when no plugin is loaded.
     */
    public static void onTrimMemory(int level) {
        if (activePlugin == null) return;
        dispatchTrimMemory(level);
    }

    private static void dispatchTrimMemory(int level) {
        if (LISTENERS.isEmpty()) return;
        if (Looper.myLooper() == Looper.getMainLooper()) {
            for (LifecycleListener l : LISTENERS) {
                try { l.onTrimMemory(level); } catch (Throwable ignored) {}
            }
        } else {
            WaylandServer.MAIN.post(() -> {
                if (activePlugin == null) return;
                for (LifecycleListener l : LISTENERS) {
                    try { l.onTrimMemory(level); } catch (Throwable ignored) {}
                }
            });
        }
    }

    /** Read-only 8-layer probe (incl. circuit breaker) suitable for Settings UI status badges. */
    public static DesktopPluginVerifier.VerificationResult probeStatus(Context ctx) {
        return DesktopPluginVerifier.verify(ctx, true);
    }

    /**
     * Verifies and loads {@value DesktopSpiVersion#PLUGIN_PACKAGE} via {@link PathClassLoader}
     * with {@code librarySearchPath = null} and {@code DesktopPluginFactory.class.getClassLoader()}
     * as parent, guarded by synchronous {@code .commit()} crash circuit-breaker persistence.
     *
     * <p>Should be invoked off the UI thread on cold load.</p>
     */
    public static LoadResult loadPlugin(Context ctx) {
        if (ctx == null) {
            return LoadResult.failure(
                DesktopPluginLogic.DesktopPluginStatus.NOT_INSTALLED, "null context");
        }
        Context app = ctx.getApplicationContext();

        /* Register package change listener lazily right before first load attempt. */
        synchronized (LOCK) {
            ensurePackageReceiverRegisteredLocked(app);
        }

        DesktopPluginVerifier.VerificationResult vr = DesktopPluginVerifier.verify(app, false);
        if (!vr.isOk()) {
            return LoadResult.failure(vr.status, vr.detail);
        }

        synchronized (LOCK) {
            LoadedPlugin cur = activePlugin;
            if (cur != null
                    && cur.fingerprint.equals(vr.fingerprint)
                    && cur.sourceDir.equals(vr.sourceDir)
                    && cur.statDev == vr.statDev
                    && cur.statIno == vr.statIno) {
                return LoadResult.ok(cur);
            }

            DesktopPluginLogic.BreakerState prevBreaker = DesktopPluginVerifier.readBreakerState(app);
            DesktopPluginLogic.BreakerDecision pre =
                DesktopPluginLogic.evaluateBeforeLoad(prevBreaker, vr.fingerprint);
            persistBreakerStateSync(app, pre.nextState);
            if (!pre.allowed) {
                if (pre.justTripped) {
                    AppLogStore.append("", AppLogStore.CAT_EVENT, "DesktopPlugin",
                        "Desktop plugin crashed on previous load; circuit breaker tripped (" + vr.fingerprint + ")");
                }
                return LoadResult.failure(
                    DesktopPluginLogic.DesktopPluginStatus.CIRCUIT_BREAKER_TRIPPED,
                    pre.blockedError);
            }

            DesktopPluginLogic.BreakerState afterState = pre.nextState;
            try {
                /* Only legal ClassLoader strategy (D2 #1): parent is host ClassLoader, libPath is null. */
                ClassLoader hostCl = DesktopPluginFactory.class.getClassLoader();
                PathClassLoader pluginCl = new PathClassLoader(vr.dexPath, null, hostCl);

                Class<?> rawCls = Class.forName(vr.factoryClassName, false, pluginCl);
                if (rawCls.getClassLoader() != pluginCl) {
                    throw new SecurityException("Factory class was not defined by plugin ClassLoader: "
                        + vr.factoryClassName);
                }
                if (!DesktopPluginFactory.class.isAssignableFrom(rawCls)) {
                    throw new ClassCastException(vr.factoryClassName
                        + " does not implement DesktopPluginFactory");
                }
                Object inst = rawCls.getDeclaredConstructor().newInstance();
                DesktopPluginFactory factory = (DesktopPluginFactory) inst;
                DesktopPluginDescriptor desc = factory.getDescriptor();
                DesktopPluginLogic.DesktopPluginStatus descStatus =
                    DesktopPluginLogic.validateDescriptor(desc, DesktopSpiVersion.PLUGIN_PACKAGE, vr.versionCode);
                if (descStatus != DesktopPluginLogic.DesktopPluginStatus.OK) {
                    DesktopPluginLogic.BreakerState failed = DesktopPluginLogic.onLoadFinished(
                        afterState, vr.fingerprint, false, "descriptor validation failed: " + descStatus);
                    persistBreakerStateSync(app, failed);
                    return LoadResult.failure(descStatus, "descriptor rejected: " + descStatus);
                }

                DesktopPluginLogic.BreakerState okState = DesktopPluginLogic.onLoadFinished(
                    afterState, vr.fingerprint, true, "");
                persistBreakerStateSync(app, okState);

                LoadedPlugin loaded = new LoadedPlugin(vr, desc, factory, pluginCl);
                activePlugin = loaded;
                sessionGenSeq++;
                AppLogStore.append("", AppLogStore.CAT_EVENT, "DesktopPlugin",
                    "Loaded desktop plugin " + desc.displayName + " v" + desc.pluginVersionName
                        + " (" + vr.versionCode + ")");
                return LoadResult.ok(loaded);
            } catch (Throwable t) {
                String summary = GuardedDesktopSession.formatThrowableSummary("loadPlugin", t);
                Log.e(TAG, "Failed to load desktop plugin: " + summary, t);
                AppLogStore.append("", AppLogStore.CAT_EVENT, "DesktopPlugin",
                    "Load failed; circuit breaker tripped: "
                        + GuardedDesktopSession.formatThrowableWithStack("loadPlugin", t));
                DesktopPluginLogic.BreakerState failed = DesktopPluginLogic.onLoadFinished(
                    afterState, vr.fingerprint, false, summary);
                persistBreakerStateSync(app, failed);
                return LoadResult.failure(DesktopPluginLogic.DesktopPluginStatus.LOAD_FAILED, summary);
            }
        }
    }

    /**
     * Checks that the pinned {@code (st_dev, st_ino)} and {@code sourceDir} of the loaded plugin
     * APK (and any splits) have not drifted on disk (protecting against {@code SIGBUS} and stale
     * lazy class loads across package updates when broadcasts are delayed).
     *
     * @return {@code true} if no plugin is loaded or all pinned inodes still match; {@code false}
     *         if drift was detected and a 3-phase atomic drain/unload was executed
     */
    public static boolean verifyPinnedInodeOrReload(Context ctx) {
        LoadedPlugin cur = activePlugin;
        if (cur == null) return true;
        if (ctx == null) {
            drainAndUnload(null, false, "null_context");
            return false;
        }
        Context app = ctx.getApplicationContext();
        PackageManager pm = app.getPackageManager();
        ApplicationInfo ai = CompanionPackageVerifier.getApplicationInfoCompat(
            pm, DesktopSpiVersion.PLUGIN_PACKAGE, 0);
        if (ai == null || !CompanionPackageVerifier.isPackageEnabled(pm, DesktopSpiVersion.PLUGIN_PACKAGE, ai)) {
            drainAndUnload(app, false, "package_missing_or_disabled");
            return false;
        }
        if (!cur.sourceDir.equals(ai.sourceDir)) {
            drainAndUnload(app, true, "source_dir_changed");
            scheduleAsyncReloadIfListening(app);
            return false;
        }
        try {
            StructStat st = Os.lstat(cur.sourceDir);
            if (!OsConstants.S_ISREG(st.st_mode) || OsConstants.S_ISLNK(st.st_mode)
                    || st.st_dev != cur.statDev || st.st_ino != cur.statIno) {
                drainAndUnload(app, true, "source_inode_drifted");
                scheduleAsyncReloadIfListening(app);
                return false;
            }
            for (DesktopPluginVerifier.PinnedFile pf : cur.pinnedFiles) {
                StructStat pst = Os.lstat(pf.path);
                if (!OsConstants.S_ISREG(pst.st_mode) || OsConstants.S_ISLNK(pst.st_mode)
                        || pst.st_dev != pf.dev || pst.st_ino != pf.ino || pst.st_size != pf.size) {
                    drainAndUnload(app, true, "split_inode_drifted");
                    scheduleAsyncReloadIfListening(app);
                    return false;
                }
            }
        } catch (Throwable t) {
            drainAndUnload(app, false, "inode_lstat_failed");
            return false;
        }
        return true;
    }

    /**
     * Executes Phase 1 of the 3-phase atomic hot-reload / unload drain:
     * atomically increments {@code sessionGenSeq} (fencing all reverse host callbacks),
     * clears {@code activePlugin} strong references (allowing ART GC to unmap old DEX),
     * and notifies active listeners to stop Choreographer, destroy sessions, and close sinks.
     */
    public static long drainAndUnload(Context ctx, boolean replacing, String reason) {
        final long nextGen;
        final boolean hadPlugin;
        synchronized (LOCK) {
            hadPlugin = activePlugin != null;
            nextGen = ++sessionGenSeq;
            activePlugin = null;
        }
        if (hadPlugin || !LISTENERS.isEmpty()) {
            AppLogStore.append("", AppLogStore.CAT_EVENT, "DesktopPlugin",
                "Unloaded desktop plugin (gen=" + nextGen + ", replacing=" + replacing
                    + ", reason=" + (reason != null ? reason : "") + ")");
            notifyUnloaded(nextGen, replacing, reason != null ? reason : "");
        }
        return nextGen;
    }

    /**
     * Creates a {@link GuardedDesktopSession} for {@code hostInfo}, wrapping {@code rawHost} in
     * a {@code sessionGen}-fenced {@link GuardedDesktopSession.GuardedHost} and wiring runtime
     * fault reporting to the persistent circuit breaker.
     */
    public static GuardedDesktopSession createGuardedSession(
            Context ctx,
            LoadedPlugin loaded,
            DesktopHost rawHost,
            DesktopHostInfo hostInfo,
            DesktopSpiLogic.OverlayTexturePool overlayPool) {
        if (ctx == null || loaded == null || rawHost == null || hostInfo == null) return null;
        Context app = ctx.getApplicationContext();
        if (!verifyPinnedInodeOrReload(app)) return null;

        final long gen = sessionGenSeq;
        if (activePlugin != loaded || gen <= 0L) return null;

        DesktopSpiLogic.OverlayTexturePool pool =
            overlayPool != null ? overlayPool : new DesktopSpiLogic.OverlayTexturePool();
        GuardedDesktopSession.GuardedHost guardedHost = new GuardedDesktopSession.GuardedHost(
            rawHost, gen, DesktopPluginManager::isSessionGenActive, pool);

        DesktopSession rawSession;
        try {
            rawSession = loaded.factory.createSession(guardedHost, hostInfo);
        } catch (Throwable t) {
            String summary = GuardedDesktopSession.formatThrowableSummary("createSession", t);
            Log.e(TAG, "Plugin createSession failed: " + summary, t);
            AppLogStore.append("", AppLogStore.CAT_EVENT, "DesktopPlugin",
                GuardedDesktopSession.formatThrowableWithStack("createSession", t));
            recordRuntimeFault(app, loaded.fingerprint, true, summary);
            return null;
        }
        if (rawSession == null) return null;

        GuardedDesktopSession guarded = new GuardedDesktopSession(
            rawSession,
            guardedHost,
            gen,
            pool,
            (faultGen, methodName, err, fatal, summary) -> {
                String detailed = GuardedDesktopSession.formatThrowableWithStack(methodName, err);
                Log.e(TAG, "Plugin fault in " + methodName + ": " + summary, err);
                AppLogStore.append("", AppLogStore.CAT_EVENT, "DesktopPlugin", detailed);
                recordRuntimeFault(app, loaded.fingerprint, fatal, summary);
            });
        guarded.setCanvasSize(hostInfo.widthPx, hostInfo.heightPx);
        return guarded;
    }

    /**
     * Records a runtime exception/error against the persistent circuit breaker.
     *
     * @return {@code true} if the circuit breaker tripped and the plugin was unloaded
     */
    public static boolean recordRuntimeFault(
            Context ctx, String fingerprint, boolean fatalError, String errorSummary) {
        if (ctx == null || fingerprint == null || fingerprint.isEmpty()) return false;
        Context app = ctx.getApplicationContext();
        boolean tripped;
        synchronized (LOCK) {
            DesktopPluginLogic.BreakerState prev = DesktopPluginVerifier.readBreakerState(app);
            DesktopPluginLogic.BreakerDecision dec = DesktopPluginLogic.onRuntimeFault(
                prev, fingerprint, fatalError, errorSummary, System.currentTimeMillis());
            persistBreakerStateSync(app, dec.nextState);
            tripped = dec.justTripped;
        }
        if (tripped) {
            AppLogStore.append("", AppLogStore.CAT_EVENT, "DesktopPlugin",
                "Circuit breaker tripped for " + fingerprint + ": " + errorSummary);
            drainAndUnload(app, false, "circuit_breaker_tripped");
        }
        return tripped;
    }

    public static void resetCircuitBreaker(Context ctx) {
        if (ctx == null) return;
        Context app = ctx.getApplicationContext();
        synchronized (LOCK) {
            persistBreakerStateSync(app, DesktopPluginLogic.BreakerState.EMPTY);
        }
    }

    public static String getBlockedError(Context ctx, String fingerprint) {
        if (ctx == null || fingerprint == null || fingerprint.isEmpty()) return "";
        return DesktopPluginLogic.blockedErrorForFingerprint(
            DesktopPluginVerifier.readBreakerState(ctx.getApplicationContext()), fingerprint);
    }

    /* ======================== ISOLATED oronix_desktop_prefs STORAGE ======================== */

    public static String getPluginPref(Context ctx, String key, String defaultValue) {
        if (ctx == null || !DesktopPluginLogic.isValidPluginPrefKey(key)) return defaultValue;
        return PrefsStore.desktopPluginPrefs(ctx).getString(key, defaultValue);
    }

    public static boolean putPluginPref(Context ctx, String key, String value) {
        if (ctx == null || !DesktopPluginLogic.isValidPluginPrefKey(key)) return false;
        SharedPreferences sp = PrefsStore.desktopPluginPrefs(ctx);
        if (value == null) {
            sp.edit().remove(key).apply();
            return true;
        }
        Map<String, ?> all = sp.getAll();
        int count = all != null ? all.size() : 0;
        boolean present = all != null && all.containsKey(key);
        if (!DesktopPluginLogic.canPutPluginPref(key, value, count, present)) {
            return false;
        }
        sp.edit().putString(key, value).apply();
        return true;
    }

    public static boolean removePluginPref(Context ctx, String key) {
        if (ctx == null || !DesktopPluginLogic.isValidPluginPrefKey(key)) return false;
        PrefsStore.desktopPluginPrefs(ctx).edit().remove(key).apply();
        return true;
    }

    /* ======================== LAZY PACKAGE RECEIVER & ASYNC RELOAD ======================== */

    private static void ensurePackageReceiverRegisteredLocked(Context app) {
        if (packageReceiver != null) return;
        BroadcastReceiver rcv = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                onPackageBroadcast(app, intent);
            }
        };
        IntentFilter filter = new IntentFilter();
        filter.addAction(Intent.ACTION_PACKAGE_REPLACED);
        filter.addAction(Intent.ACTION_PACKAGE_REMOVED);
        filter.addAction(Intent.ACTION_PACKAGE_ADDED);
        filter.addAction(Intent.ACTION_PACKAGE_CHANGED);
        filter.addAction(Intent.ACTION_PACKAGE_FULLY_REMOVED);
        filter.addDataScheme("package");
        filter.addDataSchemeSpecificPart(DesktopSpiVersion.PLUGIN_PACKAGE, PatternMatcher.PATTERN_LITERAL);
        if (Build.VERSION.SDK_INT >= 33) {
            app.registerReceiver(rcv, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            app.registerReceiver(rcv, filter);
        }
        packageReceiver = rcv;
    }

    private static void onPackageBroadcast(Context app, Intent intent) {
        if (intent == null) return;
        String action = intent.getAction();
        if (action == null) return;
        String pkg = intent.getData() != null ? intent.getData().getSchemeSpecificPart() : null;
        if (!DesktopSpiVersion.PLUGIN_PACKAGE.equals(pkg)) return;

        boolean replacing = intent.getBooleanExtra(Intent.EXTRA_REPLACING, false);
        if (Intent.ACTION_PACKAGE_REMOVED.equals(action)
                || Intent.ACTION_PACKAGE_FULLY_REMOVED.equals(action)) {
            drainAndUnload(app, replacing, action);
        } else if (Intent.ACTION_PACKAGE_CHANGED.equals(action)) {
            drainAndUnload(app, false, action);
        } else if (Intent.ACTION_PACKAGE_REPLACED.equals(action)) {
            drainAndUnload(app, true, action);
            scheduleAsyncReloadIfListening(app);
        } else if (Intent.ACTION_PACKAGE_ADDED.equals(action) && replacing) {
            drainAndUnload(app, true, action);
        }
    }

    private static void scheduleAsyncReloadIfListening(Context app) {
        if (app == null || LISTENERS.isEmpty()) return;
        ExecutorService exec;
        synchronized (LOCK) {
            if (reloadExec == null) {
                reloadExec = Executors.newSingleThreadExecutor(r -> {
                    Thread t = new Thread(r, "OronixDesktop-Reload");
                    t.setDaemon(true);
                    return t;
                });
            }
            exec = reloadExec;
        }
        try {
            exec.execute(() -> {
                LoadResult res = loadPlugin(app);
                if (res.isOk()) {
                    long gen = sessionGenSeq;
                    WaylandServer.MAIN.post(() -> {
                        if (sessionGenSeq != gen || activePlugin != res.plugin) return;
                        for (LifecycleListener l : LISTENERS) {
                            try { l.onPluginReloaded(gen, res.plugin); } catch (Throwable ignored) {}
                        }
                    });
                }
            });
        } catch (Throwable ignored) {}
    }

    private static void notifyUnloaded(long newSessionGen, boolean replacing, String reason) {
        if (LISTENERS.isEmpty()) return;
        if (Looper.myLooper() == Looper.getMainLooper()) {
            for (LifecycleListener l : LISTENERS) {
                try { l.onPluginUnloaded(newSessionGen, replacing, reason); } catch (Throwable ignored) {}
            }
        } else {
            WaylandServer.MAIN.post(() -> {
                for (LifecycleListener l : LISTENERS) {
                    try { l.onPluginUnloaded(newSessionGen, replacing, reason); } catch (Throwable ignored) {}
                }
            });
        }
    }

    private static void persistBreakerStateSync(Context app, DesktopPluginLogic.BreakerState st) {
        SharedPreferences.Editor ed = PrefsStore.prefs(app).edit();
        if (st.pendingFp.isEmpty()) ed.remove(PrefsStore.KEY_DESKTOP_PLUGIN_PENDING);
        else ed.putString(PrefsStore.KEY_DESKTOP_PLUGIN_PENDING, st.pendingFp);

        if (st.blockedFp.isEmpty()) ed.remove(PrefsStore.KEY_DESKTOP_PLUGIN_BLOCKED);
        else ed.putString(PrefsStore.KEY_DESKTOP_PLUGIN_BLOCKED, st.blockedFp);

        if (st.blockedErr.isEmpty()) ed.remove(PrefsStore.KEY_DESKTOP_PLUGIN_ERR);
        else ed.putString(PrefsStore.KEY_DESKTOP_PLUGIN_ERR, st.blockedErr);

        if (st.runtimeFailCount <= 0) {
            ed.remove(PrefsStore.KEY_DESKTOP_PLUGIN_FAIL_COUNT);
            ed.remove(PrefsStore.KEY_DESKTOP_PLUGIN_FAIL_WINDOW_MS);
        } else {
            ed.putInt(PrefsStore.KEY_DESKTOP_PLUGIN_FAIL_COUNT, st.runtimeFailCount);
            ed.putLong(PrefsStore.KEY_DESKTOP_PLUGIN_FAIL_WINDOW_MS, st.runtimeFailWindowStartMs);
        }
        /* Synchronous commit() guarantees persistence before PathClassLoader execution. */
        ed.commit();
    }
}
