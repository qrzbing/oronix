package today.honkai.oronix.desktop;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import today.honkai.oronix.desktop.spi.DesktopPluginDescriptor;
import today.honkai.oronix.desktop.spi.DesktopSpiVersion;

/**
 * Pure-JVM security policy, metadata negotiation, APK path/stat/ZIP audit, isolated preference
 * validation, and crash circuit-breaker state machine for in-process Oronix Desktop plugins.
 * Zero {@code android.*} dependencies so it runs directly under host JVM tests.
 */
public final class DesktopPluginLogic {
    public static final long MAX_PLUGIN_APK_BYTES = 16L * 1024L * 1024L;
    public static final int MAX_FACTORY_CLASS_LEN = 256;
    public static final int MAX_PREF_KEY_LEN = 64;
    public static final int MAX_PREF_KEYS = DesktopSpiVersion.MAX_PREF_KEYS;
    public static final int MAX_PREF_VALUE_BYTES = DesktopSpiVersion.MAX_PREF_VALUE_BYTES;
    public static final long RUNTIME_FAULT_WINDOW_MS = 60_000L;
    public static final int RUNTIME_FAULT_TRIP_THRESHOLD = 2;
    public static final int MAX_ERROR_SUMMARY_LEN = 256;

    public static final String ERR_CRASH = "__CRASH__";
    public static final String ERR_LOAD = "__LOAD__";

    private static final String SPI_PACKAGE_PREFIX = "today.honkai.oronix.desktop.spi.";
    private static final String[] ALLOWED_APK_PREFIXES = {
        "/data/app/",
        "/system/",
        "/product/",
        "/system_ext/"
    };

    public enum DesktopPluginStatus {
        OK,
        NOT_INSTALLED,
        DISABLED,
        UID_INVALID,
        SIGNATURE_MISMATCH,
        PERMISSION_VIOLATION,
        COMPONENT_VIOLATION,
        STORAGE_UNSAFE,
        DEBUGGABLE_REJECTED,
        BAD_METADATA,
        SPI_INCOMPATIBLE,
        PATH_UNSAFE,
        WRITABLE_DEX,
        APK_TOO_LARGE,
        NATIVE_LIB_FORBIDDEN,
        NO_DEX_FOUND,
        CIRCUIT_BREAKER_TRIPPED,
        LOAD_FAILED
    }

    public static final class ZipAuditResult {
        public final DesktopPluginStatus status;
        public final boolean hasDex;
        public final String detail;

        public ZipAuditResult(DesktopPluginStatus status, boolean hasDex, String detail) {
            this.status = status;
            this.hasDex = hasDex;
            this.detail = detail != null ? detail : "";
        }

        public boolean isOk() {
            return status == DesktopPluginStatus.OK;
        }
    }

    public static final class BreakerState {
        public static final BreakerState EMPTY = new BreakerState("", "", "", 0, 0L);

        public final String pendingFp;
        public final String blockedFp;
        public final String blockedErr;
        public final int runtimeFailCount;
        public final long runtimeFailWindowStartMs;

        public BreakerState(
                String pendingFp, String blockedFp, String blockedErr,
                int runtimeFailCount, long runtimeFailWindowStartMs) {
            this.pendingFp = pendingFp != null ? pendingFp : "";
            this.blockedFp = blockedFp != null ? blockedFp : "";
            this.blockedErr = blockedErr != null ? blockedErr : "";
            this.runtimeFailCount = Math.max(0, runtimeFailCount);
            this.runtimeFailWindowStartMs = Math.max(0L, runtimeFailWindowStartMs);
        }
    }

    public static final class BreakerDecision {
        public final boolean allowed;
        public final boolean justTripped;
        public final String blockedError;
        public final BreakerState nextState;

        public BreakerDecision(
                boolean allowed, boolean justTripped, String blockedError, BreakerState nextState) {
            this.allowed = allowed;
            this.justTripped = justTripped;
            this.blockedError = blockedError != null ? blockedError : "";
            this.nextState = nextState != null ? nextState : BreakerState.EMPTY;
        }
    }

    private DesktopPluginLogic() {}

    /* ======================== L4: PACKAGE POLICY ======================== */

    public static DesktopPluginStatus validatePackagePolicy(
            int requestedPermissionCount,
            int declaredPermissionCount,
            int activityCount,
            int serviceCount,
            int receiverCount,
            int providerCount,
            boolean externalStorage,
            boolean hostDebuggable,
            boolean pluginDebuggable) {
        if (requestedPermissionCount > 0 || declaredPermissionCount > 0) {
            return DesktopPluginStatus.PERMISSION_VIOLATION;
        }
        if (activityCount > 0 || serviceCount > 0 || receiverCount > 0 || providerCount > 0) {
            return DesktopPluginStatus.COMPONENT_VIOLATION;
        }
        if (externalStorage) {
            return DesktopPluginStatus.STORAGE_UNSAFE;
        }
        if (!hostDebuggable && pluginDebuggable) {
            return DesktopPluginStatus.DEBUGGABLE_REJECTED;
        }
        return DesktopPluginStatus.OK;
    }

    /* ======================== L5: MANIFEST METADATA & SPI NEGOTIATION ======================== */

    public static boolean isValidFactoryClassName(String className) {
        if (className == null) return false;
        int len = className.length();
        String prefix = DesktopSpiVersion.PLUGIN_CLASS_PREFIX;
        if (len <= prefix.length() || len > MAX_FACTORY_CLASS_LEN) return false;
        if (!className.startsWith(prefix)) return false;
        if (className.startsWith(SPI_PACKAGE_PREFIX)) return false;
        if (className.charAt(len - 1) == '.') return false;

        boolean prevDot = false;
        for (int i = 0; i < len; i++) {
            char c = className.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z')
                || (c >= 'A' && c <= 'Z')
                || (c >= '0' && c <= '9')
                || c == '_' || c == '.' || c == '$';
            if (!ok) return false;
            if (c == '.') {
                if (prevDot) return false;
                prevDot = true;
            } else {
                prevDot = false;
            }
        }
        return true;
    }

    public static boolean checkSpiCompatibility(
            int pluginSpiVersion, int minHostSpiVersion, int maxHostSpiVersion) {
        return checkSpiCompatibility(
            pluginSpiVersion, minHostSpiVersion, maxHostSpiVersion,
            DesktopSpiVersion.SPI_VERSION, DesktopSpiVersion.MIN_SUPPORTED_PLUGIN_SPI_VERSION);
    }

    public static boolean checkSpiCompatibility(
            int pluginSpiVersion, int minHostSpiVersion, int maxHostSpiVersion,
            int hostSpiVersion, int minSupportedPluginSpiVersion) {
        if (pluginSpiVersion < minSupportedPluginSpiVersion || pluginSpiVersion > hostSpiVersion) {
            return false;
        }
        if (minHostSpiVersion < 1 || minHostSpiVersion > hostSpiVersion) {
            return false;
        }
        if (maxHostSpiVersion < 0) {
            return false;
        }
        if (maxHostSpiVersion > 0) {
            if (maxHostSpiVersion < minHostSpiVersion || hostSpiVersion > maxHostSpiVersion) {
                return false;
            }
        }
        return true;
    }

    public static DesktopPluginStatus validateManifestMetadata(
            boolean hasSpiVersion, int spiVersion,
            boolean hasMinHostSpiVersion, int minHostSpiVersion,
            int maxHostSpiVersion, String factoryClassName) {
        if (!hasSpiVersion || !hasMinHostSpiVersion || !isValidFactoryClassName(factoryClassName)) {
            return DesktopPluginStatus.BAD_METADATA;
        }
        if (spiVersion <= 0 || minHostSpiVersion <= 0 || maxHostSpiVersion < 0) {
            return DesktopPluginStatus.BAD_METADATA;
        }
        if (!checkSpiCompatibility(spiVersion, minHostSpiVersion, maxHostSpiVersion)) {
            return DesktopPluginStatus.SPI_INCOMPATIBLE;
        }
        return DesktopPluginStatus.OK;
    }

    public static DesktopPluginStatus validateDescriptor(
            DesktopPluginDescriptor desc, String expectedPackageName, long expectedVersionCode) {
        if (desc == null || expectedPackageName == null || expectedPackageName.isEmpty()) {
            return DesktopPluginStatus.BAD_METADATA;
        }
        if (!expectedPackageName.equals(desc.pluginId)) {
            return DesktopPluginStatus.BAD_METADATA;
        }
        if (expectedVersionCode > 0L && desc.pluginVersionCode != expectedVersionCode) {
            return DesktopPluginStatus.BAD_METADATA;
        }
        if (desc.spiVersion <= 0 || desc.minHostSpiVersion <= 0 || desc.maxHostSpiVersion < 0) {
            return DesktopPluginStatus.BAD_METADATA;
        }
        if (!checkSpiCompatibility(desc.spiVersion, desc.minHostSpiVersion, desc.maxHostSpiVersion)) {
            return DesktopPluginStatus.SPI_INCOMPATIBLE;
        }
        return DesktopPluginStatus.OK;
    }

    /* ======================== L6: APK PATH & STAT VALIDATION ======================== */

    public static List<String> collectNormalizedApkPaths(String sourceDir, String[] splitSourceDirs) {
        if (sourceDir == null || sourceDir.isEmpty()) {
            return Collections.emptyList();
        }
        LinkedHashSet<String> ordered = new LinkedHashSet<>();
        ordered.add(sourceDir);
        if (splitSourceDirs != null && splitSourceDirs.length > 0) {
            List<String> splits = new ArrayList<>(splitSourceDirs.length);
            for (String s : splitSourceDirs) {
                if (s != null && !s.isEmpty() && !sourceDir.equals(s)) {
                    splits.add(s);
                }
            }
            Collections.sort(splits);
            ordered.addAll(splits);
        }
        return new ArrayList<>(ordered);
    }

    public static boolean isAllowedApkPath(String rawPath, String canonicalPath) {
        if (rawPath == null || canonicalPath == null || rawPath.isEmpty()) return false;
        if (!rawPath.equals(canonicalPath)) return false;
        if (rawPath.indexOf('\0') >= 0) return false;
        if (containsDotDotSegment(rawPath)) return false;
        if (!rawPath.toLowerCase(Locale.ROOT).endsWith(".apk")) return false;
        for (String prefix : ALLOWED_APK_PREFIXES) {
            if (rawPath.startsWith(prefix) && rawPath.length() > prefix.length()) {
                return true;
            }
        }
        return false;
    }

    private static boolean containsDotDotSegment(String path) {
        int start = 0;
        int n = path.length();
        while (start <= n) {
            int slash = path.indexOf('/', start);
            int end = slash < 0 ? n : slash;
            int segLen = end - start;
            if (segLen == 2 && path.charAt(start) == '.' && path.charAt(start + 1) == '.') {
                return true;
            }
            if (slash < 0) break;
            start = slash + 1;
        }
        return false;
    }

    public static DesktopPluginStatus validateApkFileStat(
            boolean isRegularFile, boolean isSymlink, int stUid, int stMode, boolean canWrite) {
        if (!isRegularFile || isSymlink) {
            return DesktopPluginStatus.PATH_UNSAFE;
        }
        if (stUid != 0 && stUid != 1000) {
            return DesktopPluginStatus.PATH_UNSAFE;
        }
        if ((stMode & 0022) != 0 || canWrite) {
            return DesktopPluginStatus.WRITABLE_DEX;
        }
        return DesktopPluginStatus.OK;
    }

    /* ======================== L7: APK SIZE & ZIP AUDIT ======================== */

    public static boolean isApkSizeAllowed(long sizeBytes) {
        return sizeBytes > 0L && sizeBytes <= MAX_PLUGIN_APK_BYTES;
    }

    public static boolean isForbiddenNativeZipEntry(String entryName) {
        if (entryName == null || entryName.isEmpty()) return false;
        String lower = entryName.replace('\\', '/').toLowerCase(Locale.ROOT);
        if (lower.startsWith("/")) return true;
        if (containsDotDotSegment(lower)) return true;
        return lower.startsWith("lib/") || lower.endsWith(".so") || lower.contains(".so/");
    }

    public static boolean isDexZipEntry(String entryName) {
        if (entryName == null || entryName.isEmpty()) return false;
        if ("classes.dex".equals(entryName)) return true;
        if (!entryName.startsWith("classes") || !entryName.endsWith(".dex")) return false;
        int numStart = 7;
        int numEnd = entryName.length() - 4;
        if (numEnd <= numStart || numEnd - numStart > 4) return false;
        if (entryName.charAt(numStart) == '0') return false;
        int val = 0;
        for (int i = numStart; i < numEnd; i++) {
            char c = entryName.charAt(i);
            if (c < '0' || c > '9') return false;
            val = val * 10 + (c - '0');
        }
        return val >= 2;
    }

    public static ZipAuditResult auditZipEntries(long apkSizeBytes, Iterable<String> entryNames) {
        if (apkSizeBytes <= 0L) {
            return new ZipAuditResult(DesktopPluginStatus.PATH_UNSAFE, false, "empty apk");
        }
        if (apkSizeBytes > MAX_PLUGIN_APK_BYTES) {
            return new ZipAuditResult(DesktopPluginStatus.APK_TOO_LARGE, false,
                "apk size " + apkSizeBytes + " exceeds " + MAX_PLUGIN_APK_BYTES);
        }
        boolean hasDex = false;
        if (entryNames != null) {
            for (String name : entryNames) {
                if (name == null) continue;
                if (isForbiddenNativeZipEntry(name)) {
                    return new ZipAuditResult(DesktopPluginStatus.NATIVE_LIB_FORBIDDEN, false,
                        "forbidden entry: " + name);
                }
                if (isDexZipEntry(name)) {
                    hasDex = true;
                }
            }
        }
        return new ZipAuditResult(DesktopPluginStatus.OK, hasDex, "");
    }

    /* ======================== L8: CIRCUIT BREAKER STATE MACHINE ======================== */

    public static String buildFingerprint(long versionCode, String apkSha256) {
        if (versionCode < 0L || apkSha256 == null) return "";
        String sha = apkSha256.trim().toLowerCase(Locale.ROOT);
        if (sha.isEmpty()) return "";
        return versionCode + ":" + sha;
    }

    public static String sanitizeError(String raw, String fallback) {
        if (raw == null) return fallback != null ? fallback : "";
        String clean = raw.replace('\r', ' ').replace('\n', ' ').trim();
        if (clean.isEmpty()) return fallback != null ? fallback : "";
        if (clean.length() > MAX_ERROR_SUMMARY_LEN) {
            return clean.substring(0, MAX_ERROR_SUMMARY_LEN);
        }
        return clean;
    }

    public static String blockedErrorForFingerprint(BreakerState state, String currentFp) {
        if (state == null || currentFp == null || currentFp.isEmpty()) return "";
        if (currentFp.equals(state.blockedFp)) {
            return state.blockedErr.isEmpty() ? ERR_LOAD : state.blockedErr;
        }
        if (currentFp.equals(state.pendingFp)) {
            return ERR_CRASH;
        }
        return "";
    }

    public static BreakerDecision evaluateBeforeLoad(BreakerState curState, String currentFp) {
        BreakerState st = curState != null ? curState : BreakerState.EMPTY;
        if (currentFp == null || currentFp.isEmpty()) {
            return new BreakerDecision(false, false, ERR_LOAD, st);
        }
        if (currentFp.equals(st.pendingFp)) {
            BreakerState next = new BreakerState("", currentFp, ERR_CRASH, 0, 0L);
            return new BreakerDecision(false, true, ERR_CRASH, next);
        }
        if (currentFp.equals(st.blockedFp)) {
            String err = st.blockedErr.isEmpty() ? ERR_LOAD : st.blockedErr;
            return new BreakerDecision(false, false, err, st);
        }
        /* Fresh build or upgraded version: clear stale pending/blocked markers automatically. */
        boolean sameKnownWindow = st.blockedFp.isEmpty() && st.pendingFp.isEmpty();
        BreakerState next = new BreakerState(
            currentFp, "", "",
            sameKnownWindow ? st.runtimeFailCount : 0,
            sameKnownWindow ? st.runtimeFailWindowStartMs : 0L);
        return new BreakerDecision(true, false, "", next);
    }

    public static BreakerState onLoadFinished(
            BreakerState curState, String currentFp, boolean loaded, String error) {
        BreakerState st = curState != null ? curState : BreakerState.EMPTY;
        if (currentFp == null || currentFp.isEmpty()) {
            return new BreakerState("", st.blockedFp, st.blockedErr,
                st.runtimeFailCount, st.runtimeFailWindowStartMs);
        }
        if (loaded) {
            return new BreakerState("", "", "", st.runtimeFailCount, st.runtimeFailWindowStartMs);
        }
        String err = sanitizeError(error, ERR_LOAD);
        return new BreakerState("", currentFp, err, 0, 0L);
    }

    public static BreakerDecision onRuntimeFault(
            BreakerState curState, String currentFp, boolean fatalError, String error, long nowMs) {
        BreakerState st = curState != null ? curState : BreakerState.EMPTY;
        if (currentFp == null || currentFp.isEmpty()) {
            return new BreakerDecision(false, false, sanitizeError(error, ERR_CRASH), st);
        }
        String err = sanitizeError(error, ERR_CRASH);
        if (fatalError) {
            BreakerState next = new BreakerState("", currentFp, err, 0, 0L);
            return new BreakerDecision(false, true, err, next);
        }
        long clampedNow = Math.max(0L, nowMs);
        int count;
        long windowStart;
        if (st.runtimeFailCount > 0
                && clampedNow >= st.runtimeFailWindowStartMs
                && (clampedNow - st.runtimeFailWindowStartMs) <= RUNTIME_FAULT_WINDOW_MS) {
            count = st.runtimeFailCount + 1;
            windowStart = st.runtimeFailWindowStartMs;
        } else {
            count = 1;
            windowStart = clampedNow;
        }
        if (count >= RUNTIME_FAULT_TRIP_THRESHOLD) {
            BreakerState next = new BreakerState("", currentFp, err, 0, 0L);
            return new BreakerDecision(false, true, err, next);
        }
        BreakerState next = new BreakerState("", st.blockedFp, st.blockedErr, count, windowStart);
        return new BreakerDecision(true, false, "", next);
    }

    /* ======================== ISOLATED PREFS VALIDATION ======================== */

    public static boolean isValidPluginPrefKey(String key) {
        if (key == null) return false;
        int len = key.length();
        if (len < 1 || len > MAX_PREF_KEY_LEN) return false;
        for (int i = 0; i < len; i++) {
            char c = key.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z')
                || (c >= 'A' && c <= 'Z')
                || (c >= '0' && c <= '9')
                || c == '_' || c == '.' || c == '-';
            if (!ok) return false;
        }
        return true;
    }

    public static boolean isValidPluginPrefValue(String value) {
        if (value == null) return false;
        return value.getBytes(StandardCharsets.UTF_8).length <= MAX_PREF_VALUE_BYTES;
    }

    public static boolean canPutPluginPref(
            String key, String value, int existingKeyCount, boolean keyAlreadyPresent) {
        if (!isValidPluginPrefKey(key)) return false;
        if (!isValidPluginPrefValue(value)) return false;
        if (existingKeyCount < 0) return false;
        return keyAlreadyPresent || existingKeyCount < MAX_PREF_KEYS;
    }
}
