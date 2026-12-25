package today.honkai.oronix.desktop;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import today.honkai.oronix.core.CompanionPackageVerifier;
import today.honkai.oronix.core.PosixFs;
import today.honkai.oronix.core.PrefsStore;
import today.honkai.oronix.desktop.spi.DesktopSpiVersion;

/**
 * 8-layer defense-in-depth verifier for the in-process Oronix Desktop plugin APK
 * ({@code today.honkai.oronix.desktop}).
 *
 * <p>Layers L1–L3 delegate to {@link CompanionPackageVerifier} (package existence, enabled state,
 * multi-user appId, exclusive UID, and single-signer constant-time SHA-256). Layers L4–L8 enforce
 * zero permissions/components, manifest SPI metadata negotiation, canonical read-only path &amp;
 * {@code lstat} checks across {@code sourceDir} and all {@code splitSourceDirs}, zero native
 * {@code lib/*.so} ZIP audit with {@code <= 16 MiB} size cap, SHA-256 fingerprinting with
 * {@code (st_dev, st_ino)} pinning, and persistent crash circuit-breaker checks.</p>
 */
public final class DesktopPluginVerifier {
    public static final class PinnedFile {
        public final String path;
        public final long dev;
        public final long ino;
        public final long size;

        public PinnedFile(String path, long dev, long ino, long size) {
            this.path = path;
            this.dev = dev;
            this.ino = ino;
            this.size = size;
        }
    }

    public static final class VerificationResult {
        public final DesktopPluginLogic.DesktopPluginStatus status;
        public final String detail;
        public final String packageName;
        public final long versionCode;
        public final long lastUpdateTime;
        public final String sourceDir;
        public final String dexPath;
        public final List<PinnedFile> pinnedFiles;
        public final String factoryClassName;
        public final int spiVersion;
        public final int minHostSpiVersion;
        public final int maxHostSpiVersion;
        public final String capabilitiesHint;
        public final long statDev;
        public final long statIno;
        public final String apkSha256;
        public final String fingerprint;
        public final ApplicationInfo applicationInfo;

        private VerificationResult(
                DesktopPluginLogic.DesktopPluginStatus status,
                String detail,
                String packageName,
                long versionCode,
                long lastUpdateTime,
                String sourceDir,
                String dexPath,
                List<PinnedFile> pinnedFiles,
                String factoryClassName,
                int spiVersion,
                int minHostSpiVersion,
                int maxHostSpiVersion,
                String capabilitiesHint,
                long statDev,
                long statIno,
                String apkSha256,
                String fingerprint,
                ApplicationInfo applicationInfo) {
            this.status = status;
            this.detail = detail != null ? detail : "";
            this.packageName = packageName != null ? packageName : DesktopSpiVersion.PLUGIN_PACKAGE;
            this.versionCode = versionCode;
            this.lastUpdateTime = lastUpdateTime;
            this.sourceDir = sourceDir != null ? sourceDir : "";
            this.dexPath = dexPath != null ? dexPath : "";
            this.pinnedFiles = pinnedFiles != null
                ? Collections.unmodifiableList(pinnedFiles)
                : Collections.emptyList();
            this.factoryClassName = factoryClassName != null ? factoryClassName : "";
            this.spiVersion = spiVersion;
            this.minHostSpiVersion = minHostSpiVersion;
            this.maxHostSpiVersion = maxHostSpiVersion;
            this.capabilitiesHint = capabilitiesHint != null ? capabilitiesHint : "";
            this.statDev = statDev;
            this.statIno = statIno;
            this.apkSha256 = apkSha256 != null ? apkSha256 : "";
            this.fingerprint = fingerprint != null ? fingerprint : "";
            this.applicationInfo = applicationInfo;
        }

        public boolean isOk() {
            return status == DesktopPluginLogic.DesktopPluginStatus.OK;
        }

        private static VerificationResult fail(
                DesktopPluginLogic.DesktopPluginStatus status, String detail) {
            return new VerificationResult(
                status, detail, DesktopSpiVersion.PLUGIN_PACKAGE,
                0L, 0L, "", "", Collections.emptyList(), "",
                0, 0, 0, "", 0L, 0L, "", "", null);
        }

        private static VerificationResult failWithMeta(
                DesktopPluginLogic.DesktopPluginStatus status, String detail,
                long versionCode, long lastUpdateTime, String sourceDir,
                String apkSha256, String fingerprint, ApplicationInfo ai) {
            return new VerificationResult(
                status, detail, DesktopSpiVersion.PLUGIN_PACKAGE,
                versionCode, lastUpdateTime, sourceDir, "", Collections.emptyList(), "",
                0, 0, 0, "", 0L, 0L, apkSha256, fingerprint, ai);
        }
    }

    private static final class CachedZipAudit {
        final long dev;
        final long ino;
        final long size;
        final long mtimeSec;
        final DesktopPluginLogic.ZipAuditResult result;

        CachedZipAudit(
                long dev, long ino, long size, long mtimeSec,
                DesktopPluginLogic.ZipAuditResult result) {
            this.dev = dev;
            this.ino = ino;
            this.size = size;
            this.mtimeSec = mtimeSec;
            this.result = result;
        }
    }

    private static final Map<String, CachedZipAudit> ZIP_AUDIT_CACHE = new HashMap<>();

    private DesktopPluginVerifier() {}

    public static VerificationResult verify(Context ctx) {
        return verify(ctx, true);
    }

    /**
     * Executes all 8 security verification layers against {@value DesktopSpiVersion#PLUGIN_PACKAGE}.
     *
     * @param checkCircuitBreaker if {@code true}, returns {@code CIRCUIT_BREAKER_TRIPPED} when the
     *                            computed fingerprint is blocked or left pending by a prior crash
     */
    public static VerificationResult verify(Context ctx, boolean checkCircuitBreaker) {
        if (ctx == null) {
            return VerificationResult.fail(
                DesktopPluginLogic.DesktopPluginStatus.NOT_INSTALLED, "null context");
        }
        Context app = ctx.getApplicationContext();

        /* --- L1, L2, L3: Package existence, enabled, multi-user appId, exclusive UID, same single-signer SHA-256 --- */
        int extraFlags = PackageManager.GET_PERMISSIONS
            | PackageManager.GET_META_DATA
            | PackageManager.GET_ACTIVITIES
            | PackageManager.GET_SERVICES
            | PackageManager.GET_RECEIVERS
            | PackageManager.GET_PROVIDERS
            | PackageManager.MATCH_DISABLED_COMPONENTS;
        CompanionPackageVerifier.VerifiedPackage vp = CompanionPackageVerifier.verifySameSignaturePackage(
            app, DesktopSpiVersion.PLUGIN_PACKAGE, extraFlags, true);
        if (!vp.isOk()) {
            return VerificationResult.fail(mapCompanionStatus(vp.status), "companion check: " + vp.status);
        }

        PackageInfo pi = vp.packageInfo;
        ApplicationInfo ai = vp.applicationInfo;
        if (pi == null || ai == null) {
            return VerificationResult.fail(
                DesktopPluginLogic.DesktopPluginStatus.NOT_INSTALLED, "missing package/application info");
        }

        /* --- L4: Zero permissions, zero components, internal storage, debuggable policy --- */
        int reqPerms = pi.requestedPermissions != null ? pi.requestedPermissions.length : 0;
        int declPerms = pi.permissions != null ? pi.permissions.length : 0;
        int acts = pi.activities != null ? pi.activities.length : 0;
        int svcs = pi.services != null ? pi.services.length : 0;
        int rcvs = pi.receivers != null ? pi.receivers.length : 0;
        int prvs = pi.providers != null ? pi.providers.length : 0;
        boolean externalStorage = (ai.flags & ApplicationInfo.FLAG_EXTERNAL_STORAGE) != 0;
        boolean hostDebuggable = (app.getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0;
        boolean pluginDebuggable = (ai.flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0;

        DesktopPluginLogic.DesktopPluginStatus l4 = DesktopPluginLogic.validatePackagePolicy(
            reqPerms, declPerms, acts, svcs, rcvs, prvs,
            externalStorage, hostDebuggable, pluginDebuggable);
        if (l4 != DesktopPluginLogic.DesktopPluginStatus.OK) {
            return VerificationResult.fail(l4, "package policy rejected: " + l4);
        }

        /* --- L5: Manifest <meta-data> SPI version negotiation & factory class prefix/regex --- */
        Bundle meta = ai.metaData;
        if (meta == null) {
            return VerificationResult.fail(
                DesktopPluginLogic.DesktopPluginStatus.BAD_METADATA, "missing <meta-data>");
        }
        boolean hasSpi = meta.containsKey(DesktopSpiVersion.META_SPI_VERSION);
        int spiVersion = meta.getInt(DesktopSpiVersion.META_SPI_VERSION, -1);
        boolean hasMinHost = meta.containsKey(DesktopSpiVersion.META_MIN_HOST_SPI_VERSION);
        int minHostSpiVersion = meta.getInt(DesktopSpiVersion.META_MIN_HOST_SPI_VERSION, -1);
        int maxHostSpiVersion = meta.getInt(DesktopSpiVersion.META_MAX_HOST_SPI_VERSION, 0);
        String factoryClass = meta.getString(DesktopSpiVersion.META_FACTORY_CLASS, "");
        String capsHint = meta.getString(DesktopSpiVersion.META_CAPABILITIES, "");

        DesktopPluginLogic.DesktopPluginStatus l5 = DesktopPluginLogic.validateManifestMetadata(
            hasSpi, spiVersion, hasMinHost, minHostSpiVersion, maxHostSpiVersion, factoryClass);
        if (l5 != DesktopPluginLogic.DesktopPluginStatus.OK) {
            return VerificationResult.fail(l5, "metadata check rejected: " + l5);
        }

        /* --- L6 + L7: sourceDir + sorted deduplicated splitSourceDirs path, lstat, size & ZIP audit --- */
        if (hasAnySoInNativeLibDir(ai.nativeLibraryDir)) {
            return VerificationResult.fail(
                DesktopPluginLogic.DesktopPluginStatus.NATIVE_LIB_FORBIDDEN,
                "nativeLibraryDir contains .so");
        }

        List<String> apkPaths = DesktopPluginLogic.collectNormalizedApkPaths(
            ai.sourceDir, ai.splitSourceDirs);
        if (apkPaths.isEmpty()) {
            return VerificationResult.fail(
                DesktopPluginLogic.DesktopPluginStatus.PATH_UNSAFE, "missing sourceDir");
        }

        List<String> dexPaths = new ArrayList<>(apkPaths.size());
        List<PinnedFile> pinnedFiles = new ArrayList<>(apkPaths.size());
        long baseDev = 0L;
        long baseIno = 0L;
        String baseSha = "";
        StringBuilder splitShaChain = null;

        for (String rawPath : apkPaths) {
            File file = new File(rawPath);
            String canonical;
            try {
                canonical = file.getCanonicalPath();
            } catch (Throwable t) {
                return VerificationResult.fail(
                    DesktopPluginLogic.DesktopPluginStatus.PATH_UNSAFE, "canonical path failed");
            }
            if (!DesktopPluginLogic.isAllowedApkPath(rawPath, canonical)) {
                return VerificationResult.fail(
                    DesktopPluginLogic.DesktopPluginStatus.PATH_UNSAFE, "disallowed apk path: " + rawPath);
            }
            StructStat st;
            try {
                st = Os.lstat(rawPath);
            } catch (Throwable t) {
                return VerificationResult.fail(
                    DesktopPluginLogic.DesktopPluginStatus.PATH_UNSAFE, "lstat failed: " + rawPath);
            }
            DesktopPluginLogic.DesktopPluginStatus statStatus = DesktopPluginLogic.validateApkFileStat(
                OsConstants.S_ISREG(st.st_mode),
                OsConstants.S_ISLNK(st.st_mode),
                st.st_uid,
                st.st_mode,
                file.canWrite());
            if (statStatus != DesktopPluginLogic.DesktopPluginStatus.OK) {
                return VerificationResult.fail(statStatus, "stat check failed for " + rawPath);
            }
            if (!DesktopPluginLogic.isApkSizeAllowed(st.st_size)
                    || !DesktopPluginLogic.isApkSizeAllowed(file.length())) {
                return VerificationResult.fail(
                    DesktopPluginLogic.DesktopPluginStatus.APK_TOO_LARGE,
                    "apk size exceeds limit: " + rawPath);
            }

            DesktopPluginLogic.ZipAuditResult zipRes = auditApkZipCached(file, st);
            if (!zipRes.isOk()) {
                return VerificationResult.fail(zipRes.status, zipRes.detail);
            }
            if (zipRes.hasDex) {
                dexPaths.add(rawPath);
            }
            pinnedFiles.add(new PinnedFile(rawPath, st.st_dev, st.st_ino, st.st_size));

            String sha = PosixFs.fileSha256(file);
            if (sha.isEmpty()) {
                return VerificationResult.fail(
                    DesktopPluginLogic.DesktopPluginStatus.PATH_UNSAFE, "sha256 failed: " + rawPath);
            }
            if (rawPath.equals(ai.sourceDir)) {
                baseDev = st.st_dev;
                baseIno = st.st_ino;
                baseSha = sha;
            } else {
                if (splitShaChain == null) {
                    splitShaChain = new StringBuilder(baseSha);
                }
                splitShaChain.append('|').append(sha);
            }
        }

        if (dexPaths.isEmpty()) {
            return VerificationResult.fail(
                DesktopPluginLogic.DesktopPluginStatus.NO_DEX_FOUND, "no classes*.dex found");
        }

        /* --- L8: Fingerprint & pinned inode + optional circuit-breaker pre-check --- */
        String effectiveSha = splitShaChain != null
            ? PosixFs.sha256Hex(splitShaChain.toString().getBytes(StandardCharsets.UTF_8))
            : baseSha;
        long versionCode = pi.getLongVersionCode();
        String fingerprint = DesktopPluginLogic.buildFingerprint(versionCode, effectiveSha);
        if (fingerprint.isEmpty()) {
            return VerificationResult.fail(
                DesktopPluginLogic.DesktopPluginStatus.PATH_UNSAFE, "empty fingerprint");
        }

        if (checkCircuitBreaker) {
            DesktopPluginLogic.BreakerState breaker = readBreakerState(app);
            String blockedErr = DesktopPluginLogic.blockedErrorForFingerprint(breaker, fingerprint);
            if (!blockedErr.isEmpty()) {
                return VerificationResult.failWithMeta(
                    DesktopPluginLogic.DesktopPluginStatus.CIRCUIT_BREAKER_TRIPPED,
                    blockedErr, versionCode, pi.lastUpdateTime, ai.sourceDir,
                    effectiveSha, fingerprint, ai);
            }
        }

        StringBuilder dexPathBuilder = new StringBuilder();
        for (int i = 0; i < dexPaths.size(); i++) {
            if (i > 0) dexPathBuilder.append(File.pathSeparatorChar);
            dexPathBuilder.append(dexPaths.get(i));
        }

        return new VerificationResult(
            DesktopPluginLogic.DesktopPluginStatus.OK,
            "",
            DesktopSpiVersion.PLUGIN_PACKAGE,
            versionCode,
            pi.lastUpdateTime,
            ai.sourceDir,
            dexPathBuilder.toString(),
            pinnedFiles,
            factoryClass,
            spiVersion,
            minHostSpiVersion,
            maxHostSpiVersion,
            capsHint,
            baseDev,
            baseIno,
            effectiveSha,
            fingerprint,
            ai);
    }

    static DesktopPluginLogic.BreakerState readBreakerState(Context ctx) {
        SharedPreferences sp = PrefsStore.prefs(ctx);
        return new DesktopPluginLogic.BreakerState(
            sp.getString(PrefsStore.KEY_DESKTOP_PLUGIN_PENDING, ""),
            sp.getString(PrefsStore.KEY_DESKTOP_PLUGIN_BLOCKED, ""),
            sp.getString(PrefsStore.KEY_DESKTOP_PLUGIN_ERR, ""),
            sp.getInt(PrefsStore.KEY_DESKTOP_PLUGIN_FAIL_COUNT, 0),
            sp.getLong(PrefsStore.KEY_DESKTOP_PLUGIN_FAIL_WINDOW_MS, 0L));
    }

    private static DesktopPluginLogic.DesktopPluginStatus mapCompanionStatus(
            CompanionPackageVerifier.Status st) {
        if (st == null) return DesktopPluginLogic.DesktopPluginStatus.NOT_INSTALLED;
        switch (st) {
            case OK: return DesktopPluginLogic.DesktopPluginStatus.OK;
            case DISABLED: return DesktopPluginLogic.DesktopPluginStatus.DISABLED;
            case UID_INVALID: return DesktopPluginLogic.DesktopPluginStatus.UID_INVALID;
            case SIGNATURE_MISMATCH: return DesktopPluginLogic.DesktopPluginStatus.SIGNATURE_MISMATCH;
            case NOT_INSTALLED:
            case INVALID_ARGS:
            default:
                return DesktopPluginLogic.DesktopPluginStatus.NOT_INSTALLED;
        }
    }

    private static boolean hasAnySoInNativeLibDir(String nativeLibDir) {
        if (nativeLibDir == null || nativeLibDir.isEmpty()) return false;
        try {
            StructStat st = Os.lstat(nativeLibDir);
            if (OsConstants.S_ISLNK(st.st_mode) || !OsConstants.S_ISDIR(st.st_mode)) {
                return false;
            }
            return containsSoRecursive(new File(nativeLibDir), 0);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean containsSoRecursive(File dir, int depth) {
        if (dir == null || depth > 4) return false;
        File[] children = dir.listFiles();
        if (children == null) return false;
        for (File c : children) {
            if (c == null) continue;
            try {
                StructStat st = Os.lstat(c.getPath());
                if (OsConstants.S_ISLNK(st.st_mode)) continue;
                if (OsConstants.S_ISDIR(st.st_mode)) {
                    if (containsSoRecursive(c, depth + 1)) return true;
                } else if (c.getName().toLowerCase(Locale.ROOT).endsWith(".so")) {
                    return true;
                }
            } catch (Throwable ignored) {}
        }
        return false;
    }

    private static DesktopPluginLogic.ZipAuditResult auditApkZipCached(File file, StructStat st) {
        String key = file.getPath();
        synchronized (ZIP_AUDIT_CACHE) {
            CachedZipAudit cached = ZIP_AUDIT_CACHE.get(key);
            if (cached != null
                    && cached.dev == st.st_dev
                    && cached.ino == st.st_ino
                    && cached.size == st.st_size
                    && cached.mtimeSec == st.st_mtime) {
                return cached.result;
            }
        }
        DesktopPluginLogic.ZipAuditResult res;
        try (ZipFile zf = new ZipFile(file)) {
            boolean hasDex = false;
            Enumeration<? extends ZipEntry> en = zf.entries();
            while (en.hasMoreElements()) {
                ZipEntry entry = en.nextElement();
                if (entry == null) continue;
                String name = entry.getName();
                if (DesktopPluginLogic.isForbiddenNativeZipEntry(name)) {
                    res = new DesktopPluginLogic.ZipAuditResult(
                        DesktopPluginLogic.DesktopPluginStatus.NATIVE_LIB_FORBIDDEN,
                        false,
                        "forbidden native entry in " + file.getName() + ": " + name);
                    cacheZipAudit(key, st, res);
                    return res;
                }
                if (DesktopPluginLogic.isDexZipEntry(name)) {
                    hasDex = true;
                }
            }
            res = new DesktopPluginLogic.ZipAuditResult(
                DesktopPluginLogic.DesktopPluginStatus.OK, hasDex, "");
        } catch (Throwable t) {
            return new DesktopPluginLogic.ZipAuditResult(
                DesktopPluginLogic.DesktopPluginStatus.PATH_UNSAFE,
                false,
                "zip audit failed: " + t.getMessage());
        }
        cacheZipAudit(key, st, res);
        return res;
    }

    private static void cacheZipAudit(
            String key, StructStat st, DesktopPluginLogic.ZipAuditResult res) {
        synchronized (ZIP_AUDIT_CACHE) {
            if (ZIP_AUDIT_CACHE.size() > 32) ZIP_AUDIT_CACHE.clear();
            ZIP_AUDIT_CACHE.put(key, new CachedZipAudit(st.st_dev, st.st_ino, st.st_size, st.st_mtime, res));
        }
    }
}
