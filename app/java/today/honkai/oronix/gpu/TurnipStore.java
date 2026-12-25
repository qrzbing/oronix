package today.honkai.oronix.gpu;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PushbackInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipFile;
import org.json.JSONObject;
import today.honkai.oronix.I18n;
import today.honkai.oronix.S;
import today.honkai.oronix.WaylandServer;
import today.honkai.oronix.core.GuestConfigLogic;
import today.honkai.oronix.core.GuestPathResolver;
import today.honkai.oronix.core.MirrorLogic;
import today.honkai.oronix.core.NixCommonLogic;
import today.honkai.oronix.core.PosixFs;
import today.honkai.oronix.core.PrefsStore;
import today.honkai.oronix.distro.Instance;
import today.honkai.oronix.distro.InstanceProvisioner;
import today.honkai.oronix.distro.InstanceStore;
import today.honkai.oronix.distro.SharedNixStore;

/**
 * Host Turnip (Android Bionic) atomic storage, ELF/ZIP validation, crash circuit breaker,
 * and ground-truth Guest Turnip Nix GC-root probing.
 */
public final class TurnipStore {
    private static final String HOST_TURNIP_ACTIVE_FILE = "active-host-turnip.txt";
    private static final String HOST_META_KEY = PrefsStore.KEY_TURNIP_META_PREFIX + "host";
    /* Lock invariant: HOST_TURNIP_LOCK lives on TurnipStore and is NEVER nested inside SharedNixStore.NIX_LOCK. */
    private static final Object HOST_TURNIP_LOCK = new Object();
    /* Serializes in-process SysVk probe/load breaker transitions (WaylandServer.class -> HOST_SYSVK_LOCK). */
    public static final Object HOST_SYSVK_LOCK = new Object();
    private static volatile boolean sysVkOpInFlight;

    private static final class FileShaMemo {
        final String path;
        final long len;
        final long mtime;
        final String sha;

        FileShaMemo(String path, long len, long mtime, String sha) {
            this.path = path;
            this.len = len;
            this.mtime = mtime;
            this.sha = sha;
        }
    }

    private static volatile FileShaMemo cachedHostSha;

    private static String memoizedHostSha256(File f) {
        if (f == null || !f.isFile() || PosixFs.isSymlink(f)) return "";
        String path = f.getPath();
        long len = f.length();
        long mtime = f.lastModified();
        FileShaMemo memo = cachedHostSha;
        if (memo != null && len == memo.len && mtime == memo.mtime && path.equals(memo.path)) {
            return memo.sha;
        }
        String sha = PosixFs.fileSha256(f);
        if (!sha.isEmpty()) {
            cachedHostSha = new FileShaMemo(path, len, mtime, sha);
        }
        return sha;
    }

    static final class TurnipMeta {
        final String family;
        final String repo;
        final String tag;
        final String asset;
        final String variant;
        final String label;
        final String sha;

        TurnipMeta(String repo, String tag, String asset, String variant, String label, String sha) {
            this(TurnipLogic.inferFamilyFromFileName(
                (asset != null ? asset : "") + " " + (variant != null ? variant : "") + " " + (repo != null ? repo : "")),
                repo, tag, asset, variant, label, sha);
        }

        TurnipMeta(String family, String repo, String tag, String asset, String variant, String label, String sha) {
            this.family = (family != null && !family.trim().isEmpty())
                ? family.trim().toLowerCase(Locale.US) : TurnipLogic.FAMILY_TURNIP;
            this.repo = repo != null ? repo : "";
            this.tag = tag != null ? tag : "";
            this.asset = asset != null ? asset : "";
            this.variant = variant != null ? variant : "";
            this.label = label != null ? label : "";
            this.sha = sha != null ? sha : "";
        }

        String displayName() {
            if (!tag.isEmpty()) return variant.isEmpty() ? tag : (tag + " \u00b7 " + variant);
            return label;
        }

        TurnipMeta withSha(String newSha) {
            return new TurnipMeta(family, repo, tag, asset, variant, label, newSha);
        }
    }

    public static final class InstalledHostInfo {
        public final String family;
        public final String variant;
        public final String tag;
        public final String fileName;
        public final String repo;

        public InstalledHostInfo(String family, String variant, String tag) {
            this(family, variant, tag, "", "");
        }

        public InstalledHostInfo(String family, String variant, String tag, String fileName) {
            this(family, variant, tag, fileName, "");
        }

        public InstalledHostInfo(String family, String variant, String tag, String fileName, String repo) {
            this.family = family != null ? family.trim().toLowerCase(Locale.US) : "";
            this.variant = variant != null ? variant.trim() : "";
            this.tag = tag != null ? tag.trim() : "";
            this.fileName = fileName != null ? fileName.trim() : "";
            this.repo = repo != null ? repo.trim() : "";
        }

        public boolean hasVariant() {
            return !family.isEmpty() && !variant.isEmpty();
        }
    }

    public static final class HostTurnipAttempt {
        public final String path;
        public final String sha;
        public final boolean justTripped;

        public HostTurnipAttempt(String path, String sha, boolean justTripped) {
            this.path = path;
            this.sha = sha;
            this.justTripped = justTripped;
        }
    }

    public static final class HostSysVkAttempt {
        public final boolean allowed;
        public final String fingerprint;
        public final boolean justTripped;

        public HostSysVkAttempt(boolean allowed, String fingerprint, boolean justTripped) {
            this.allowed = allowed;
            this.fingerprint = fingerprint != null ? fingerprint : "";
            this.justTripped = justTripped;
        }
    }

    private static final class ExtractedZip {
        final String metaName;
        final String family;

        ExtractedZip(String metaName, String family) {
            this.metaName = metaName != null ? metaName : "";
            this.family = (family != null && !family.isEmpty()) ? family : TurnipLogic.FAMILY_TURNIP;
        }
    }

    private TurnipStore() {}

    /* ======================== 1. HOST TURNIP STORAGE & CIRCUIT BREAKER ======================== */

    static File hostTurnipDir(Context ctx) {
        return new File(ctx.getApplicationContext().getFilesDir(), "turnip-host");
    }

    private static boolean isManagedHostDriverSo(String name) {
        if (name == null || !name.endsWith(".so")) return false;
        return name.startsWith("libvulkan_freedreno") || name.startsWith("libvulkan_panfrost");
    }

    private static long hostPageSize() {
        try {
            long ps = Os.sysconf(OsConstants._SC_PAGESIZE);
            if (ps >= 4096L) return ps;
        } catch (Throwable ignored) {}
        return 4096L;
    }

    public static File hostTurnipFile(Context ctx) {
        File dir = hostTurnipDir(ctx);
        synchronized (HOST_TURNIP_LOCK) {
            String activeName = PosixFs.readTrimmed(new File(dir, HOST_TURNIP_ACTIVE_FILE));
            if (TurnipLogic.isSafeHostDriverFileName(activeName)) {
                File active = new File(dir, activeName);
                if (active.isFile() && !PosixFs.isSymlink(active)) return active;
            }
            String[] legacyNames = { "libvulkan_freedreno.so", "libvulkan_panfrost.so" };
            for (String legacyName : legacyNames) {
                File legacy = new File(dir, legacyName);
                if (legacy.isFile() && !PosixFs.isSymlink(legacy)) {
                    String sha = PosixFs.fileSha256(legacy);
                    String fam = TurnipLogic.inferFamilyFromFileName(legacyName);
                    String hashedName = TurnipLogic.hostDriverFileName(fam, sha);
                    if (!hashedName.equals(legacyName)) {
                        File hashed = new File(dir, hashedName);
                        try {
                            if (hashed.isFile() && !PosixFs.isSymlink(hashed) && sha.equals(PosixFs.fileSha256(hashed))) {
                                legacy.delete();
                            } else {
                                Os.rename(legacy.getPath(), hashed.getPath());
                            }
                            writeActiveHostTurnipName(dir, hashedName);
                            return hashed;
                        } catch (Throwable ignored) {}
                    }
                    return legacy;
                }
            }
            return new File(dir, "libvulkan_freedreno.so");
        }
    }

    public static String activeHostDriverFamily(Context ctx) {
        File f = hostTurnipFile(ctx);
        if (f == null || !f.isFile() || PosixFs.isSymlink(f)) return "";
        TurnipMeta meta = getHostTurnipMeta(ctx, f);
        if (meta != null && !meta.family.isEmpty()) return meta.family;
        return TurnipLogic.inferFamilyFromFileName(f.getName());
    }

    /**
     * Reads installed Host GPU driver family/variant/tag metadata from disk + prefs.
     * Returns {@code null} when no host driver file exists; for custom local imports or
     * unindexed files, {@link InstalledHostInfo#variant} is empty.
     */
    public static InstalledHostInfo readInstalledHostDriver(Context ctx) {
        if (ctx == null) return null;
        File f = hostTurnipFile(ctx);
        if (f == null || !f.isFile() || PosixFs.isSymlink(f)) return null;
        TurnipMeta meta = getHostTurnipMeta(ctx, f);
        String fam = (meta != null && !meta.family.isEmpty())
            ? meta.family : TurnipLogic.inferFamilyFromFileName(f.getName());
        String variant = meta != null ? meta.variant : "";
        String tag = meta != null ? meta.tag : "";
        String repo = meta != null ? meta.repo : "";
        return new InstalledHostInfo(fam, variant, tag, f.getName(), repo);
    }

    /**
     * Reads installed Host driver metadata only when Host GPU mode uses the custom host .so
     * ({@code auto} or {@code custom}); returns {@code null} in {@code off} or {@code system} mode.
     */
    public static InstalledHostInfo readActiveHostDriver(Context ctx) {
        if (ctx == null) return null;
        String mode = PrefsStore.getHostGpuMode(ctx);
        if (!GuestConfigLogic.HOST_GPU_MODE_AUTO.equals(mode)
                && !GuestConfigLogic.HOST_GPU_MODE_CUSTOM.equals(mode)) {
            return null;
        }
        return readInstalledHostDriver(ctx);
    }

    /** Reads the disk-cached {@code drivers.json} catalog (call off the UI thread). */
    public static TurnipLogic.DriverCatalog readCachedCatalog(Context ctx) {
        if (ctx == null) return null;
        TurnipRepo.CachedCatalog cc = TurnipRepo.readCachedCatalog(ctx);
        return cc != null ? cc.catalog : null;
    }

    private static void writeActiveHostTurnipName(File dir, String fileName) throws IOException {
        File target = new File(dir, HOST_TURNIP_ACTIVE_FILE);
        File tmp = new File(dir, "." + HOST_TURNIP_ACTIVE_FILE + "." + PosixFs.TMP_SEQ.incrementAndGet() + ".tmp");
        boolean committed = false;
        try {
            try (FileOutputStream fos = new FileOutputStream(tmp)) {
                fos.write((fileName + "\n").getBytes(StandardCharsets.UTF_8));
                fos.getFD().sync();
            }
            try { Os.rename(tmp.getPath(), target.getPath()); }
            catch (ErrnoException e) { throw new IOException(e.getMessage(), e); }
            committed = true;
        } finally {
            if (!committed) tmp.delete();
        }
    }

    private static File commitHostTurnipStaged(Context app, File stage, String family) throws IOException {
        File dir = hostTurnipDir(app);
        String sha = PosixFs.fileSha256(stage);
        if (sha.isEmpty()) throw new IOException(I18n.t(S.distro_err_write_driver, "sha256 failed"));
        String hashedName = TurnipLogic.hostDriverFileName(family, sha);
        File dst = new File(dir, hashedName);
        synchronized (HOST_TURNIP_LOCK) {
            try { Os.rename(stage.getPath(), dst.getPath()); }
            catch (ErrnoException e) { throw new IOException(I18n.t(S.distro_err_write_driver, e.getMessage()), e); }
            writeActiveHostTurnipName(dir, hashedName);
            File[] files = dir.listFiles();
            if (files != null) {
                for (File f : files) {
                    if (f != null && !hashedName.equals(f.getName()) && isManagedHostDriverSo(f.getName())) {
                        f.delete();
                    }
                }
            }
            cachedHostSha = new FileShaMemo(dst.getPath(), dst.length(), dst.lastModified(), sha);
            return dst;
        }
    }

    static TurnipMeta getHostTurnipMeta(Context ctx) {
        return getHostTurnipMeta(ctx, hostTurnipFile(ctx));
    }

    static TurnipMeta getHostTurnipMeta(Context ctx, File f) {
        if (f == null || !f.isFile() || PosixFs.isSymlink(f)) return null;
        return getHostTurnipMetaForSha(ctx, memoizedHostSha256(f));
    }

    private static TurnipMeta getHostTurnipMetaForSha(Context ctx, String fileSha) {
        if (fileSha == null || fileSha.isEmpty()) return null;
        String raw = PrefsStore.prefs(ctx).getString(HOST_META_KEY, "");
        if (raw.isEmpty()) return null;
        try {
            JSONObject o = new JSONObject(raw);
            if (!fileSha.equals(o.optString("sha", ""))) return null;
            String repo = o.optString("repo", "");
            String asset = o.optString("asset", "");
            String variant = o.optString("variant", "");
            String label = o.optString("label", "");
            String fam = o.optString("family", "").trim();
            if (fam.isEmpty()) {
                fam = TurnipLogic.inferFamilyFromFileName(asset + " " + variant + " " + repo + " " + label);
            }
            return new TurnipMeta(fam, repo, o.optString("tag", ""),
                asset, variant, label, fileSha);
        } catch (Throwable ignored) {
            return null;
        }
    }

    static String hostTurnipSummary(File f) {
        if (f == null || !f.isFile() || PosixFs.isSymlink(f)) return "";
        String sha = memoizedHostSha256(f);
        return InstanceStore.formatBytes(f.length()) + (sha.length() >= 8 ? (" · SHA-256 " + sha.substring(0, 8)) : "");
    }

    public static String hostTurnipSummaryWithMeta(Context ctx) {
        File f = hostTurnipFile(ctx);
        if (f == null || !f.isFile() || PosixFs.isSymlink(f)) return "";
        String sha = memoizedHostSha256(f);
        String base = InstanceStore.formatBytes(f.length()) + (sha.length() >= 8 ? (" · SHA-256 " + sha.substring(0, 8)) : "");
        TurnipMeta meta = getHostTurnipMetaForSha(ctx, sha);
        String name = meta != null ? meta.displayName() : "";
        return name.isEmpty() ? base : (name + " · " + base);
    }

    private static String importHostTurnipFile(InputStream in, File dst, String nameHint) throws IOException {
        if (in == null) throw new IOException(I18n.t(S.distro_err_open_file));
        File parent = dst.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
            throw new IOException(I18n.t(S.distro_err_create_dir, parent.getPath()));
        }
        File tmp = new File(parent, dst.getName() + "." + PosixFs.TMP_SEQ.incrementAndGet() + ".tmp");
        byte[] head = new byte[TurnipLogic.TURNIP_PROBE_BYTES];
        int headLen = 0;
        long total = 0;
        boolean committed = false;
        try {
            try (OutputStream out = new BufferedOutputStream(new FileOutputStream(tmp), 65536)) {
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) > 0) {
                    total += n;
                    if (total > TurnipLogic.TURNIP_MAX_BYTES) throw new IOException(I18n.t(S.distro_err_turnip_too_large));
                    if (headLen < head.length) {
                        int take = Math.min(n, head.length - headLen);
                        System.arraycopy(buf, 0, head, headLen, take);
                        headLen += take;
                    }
                    out.write(buf, 0, n);
                }
            }
            if (total == 0) throw new IOException(I18n.t(S.distro_err_file_empty));
            String err = TurnipLogic.validateHostTurnipElf(head, headLen, hostPageSize());
            if (err != null) throw new IOException(err);
            String family = TurnipLogic.inferFamilyFromElf(head, headLen, nameHint);
            try { Os.chmod(tmp.getPath(), 0444); } catch (Throwable ignored) {}
            try { Os.rename(tmp.getPath(), dst.getPath()); }
            catch (ErrnoException e) { throw new IOException(I18n.t(S.distro_err_write_driver, e.getMessage()), e); }
            committed = true;
            return family;
        } finally {
            if (!committed) tmp.delete();
        }
    }

    private static ExtractedZip extractHostTurnipZip(File zipFile, File dst) throws IOException {
        try (ZipFile zf = new ZipFile(zipFile)) {
            List<String> names = new ArrayList<>();
            ZipEntry metaEntry = null;
            Enumeration<? extends ZipEntry> en = zf.entries();
            while (en.hasMoreElements()) {
                ZipEntry e = en.nextElement();
                names.add(e.getName());
                if (!e.isDirectory() && metaEntry == null
                        && "meta.json".equalsIgnoreCase(MirrorLogic.baseName(e.getName().replace('\\', '/')))) {
                    metaEntry = e;
                }
            }
            String metaLib = "", metaName = "";
            if (metaEntry != null) {
                try (InputStream in = zf.getInputStream(metaEntry)) {
                    ByteArrayOutputStream bos = new ByteArrayOutputStream(1024);
                    byte[] buf = new byte[4096];
                    int n;
                    while ((n = in.read(buf)) > 0 && bos.size() + n <= 64 * 1024) bos.write(buf, 0, n);
                    if (bos.size() > 0) {
                        JSONObject o = new JSONObject(bos.toString(StandardCharsets.UTF_8.name()));
                        metaLib = o.optString("libraryName", "").trim();
                        metaName = o.optString("name", "").trim();
                    }
                } catch (Throwable ignored) {}
            }
            String chosen = TurnipLogic.chooseTurnipZipEntry(names, metaLib);
            ZipEntry soEntry = chosen != null ? zf.getEntry(chosen) : null;
            if (soEntry == null || soEntry.isDirectory()) throw new IOException(I18n.t(S.distro_err_zip_no_so));
            String family;
            try (InputStream in = zf.getInputStream(soEntry)) {
                family = importHostTurnipFile(in, dst, metaLib + " " + chosen);
            }
            return new ExtractedZip(metaName, family);
        } catch (ZipException e) {
            throw new IOException(I18n.t(S.distro_err_zip_invalid), e);
        }
    }

    private static File prepareHostStage(Context app) throws IOException {
        if (!"arm64-v8a".equals(InstanceProvisioner.deviceAbi())) {
            throw new IOException(I18n.t(S.distro_err_host_turnip_abi, InstanceProvisioner.deviceAbi()));
        }
        File dir = hostTurnipDir(app);
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException(I18n.t(S.distro_err_create_dir, dir.getPath()));
        return new File(dir, "libvulkan_driver.stage." + PosixFs.TMP_SEQ.incrementAndGet() + ".tmp");
    }

    private static void finalizeHostInstall(Context app, File dst, TurnipMeta meta) {
        String sha = PosixFs.fileSha256(dst);
        SharedPreferences.Editor ed = PrefsStore.prefs(app).edit();
        if (meta != null && !sha.isEmpty()) {
            try {
                TurnipMeta m = meta.withSha(sha);
                ed.putString(HOST_META_KEY, new JSONObject()
                    .put("family", m.family).put("repo", m.repo).put("tag", m.tag).put("asset", m.asset)
                    .put("variant", m.variant).put("label", m.label).put("sha", m.sha).toString());
            } catch (Throwable ignored) {}
        } else {
            ed.remove(HOST_META_KEY);
        }
        ed.remove(PrefsStore.KEY_HOST_TURNIP_PENDING)
            .remove(PrefsStore.KEY_HOST_TURNIP_BLOCKED)
            .remove(PrefsStore.KEY_HOST_TURNIP_ERR)
            .commit();
    }

    /** Imports a local Host Vulkan .so or .zip archive (auto-detected by magic bytes). */
    static void importHostTurnipStream(Context ctx, InputStream in, String fallbackLabel) throws IOException {
        if (in == null) throw new IOException(I18n.t(S.distro_err_open_file));
        Context app = ctx.getApplicationContext();
        File stage = prepareHostStage(app);
        boolean committed = false;
        try {
            PushbackInputStream pb = new PushbackInputStream(in, 4);
            byte[] magic = new byte[4];
            int got = 0;
            while (got < 4) { int r = pb.read(magic, got, 4 - got); if (r <= 0) break; got += r; }
            if (got == 0) throw new IOException(I18n.t(S.distro_err_file_empty));
            pb.unread(magic, 0, got);
            String label = fallbackLabel != null ? fallbackLabel.trim() : "";
            String family;
            if (MirrorLogic.isZipHeader(magic, got)) {
                File tmpZip = new File(stage.getParentFile(), stage.getName() + "." + PosixFs.TMP_SEQ.incrementAndGet() + ".zip.tmp");
                try {
                    try (OutputStream out = new BufferedOutputStream(new FileOutputStream(tmpZip), 65536)) {
                        byte[] buf = new byte[65536];
                        long total = 0;
                        int n;
                        while ((n = pb.read(buf)) > 0) {
                            total += n;
                            if (total > TurnipLogic.TURNIP_MAX_BYTES) throw new IOException(I18n.t(S.distro_err_zip_too_large));
                            out.write(buf, 0, n);
                        }
                    }
                    ExtractedZip ext = extractHostTurnipZip(tmpZip, stage);
                    if (!ext.metaName.isEmpty()) label = ext.metaName;
                    family = ext.family;
                } finally {
                    tmpZip.delete();
                }
            } else {
                family = importHostTurnipFile(pb, stage, label);
            }
            File finalDst = commitHostTurnipStaged(app, stage, family);
            committed = true;
            finalizeHostInstall(app, finalDst,
                label.isEmpty() ? new TurnipMeta(family, "", "", "", "", "", "")
                    : new TurnipMeta(family, "", "", "", "", label, ""));
        } finally {
            if (!committed) stage.delete();
        }
    }

    static void importHostTurnipZip(Context ctx, File zipFile, TurnipMeta meta) throws IOException {
        Context app = ctx.getApplicationContext();
        File stage = prepareHostStage(app);
        boolean committed = false;
        try {
            ExtractedZip ext = extractHostTurnipZip(zipFile, stage);
            String fam = (meta != null && !meta.family.isEmpty()) ? meta.family : ext.family;
            File finalDst = commitHostTurnipStaged(app, stage, fam);
            committed = true;
            TurnipMeta finalMeta = meta != null
                ? new TurnipMeta(fam, meta.repo, meta.tag, meta.asset, meta.variant, meta.label, meta.sha)
                : new TurnipMeta(fam, "", "", "", "", ext.metaName, "");
            finalizeHostInstall(app, finalDst, finalMeta);
        } finally {
            if (!committed) stage.delete();
        }
    }

    static void removeHostTurnip(Context ctx) {
        Context app = ctx.getApplicationContext();
        File dir = hostTurnipDir(app);
        synchronized (HOST_TURNIP_LOCK) {
            new File(dir, HOST_TURNIP_ACTIVE_FILE).delete();
            File[] files = dir.listFiles();
            if (files != null) {
                for (File f : files) {
                    if (f != null && isManagedHostDriverSo(f.getName())) {
                        f.delete();
                    }
                }
            }
            cachedHostSha = null;
        }
        PrefsStore.prefs(app).edit().remove(HOST_META_KEY).apply();
        resetHostTurnipBreaker(app);
    }

    static void resetHostTurnipBreaker(Context ctx) {
        PrefsStore.prefs(ctx).edit()
            .remove(PrefsStore.KEY_HOST_TURNIP_PENDING)
            .remove(PrefsStore.KEY_HOST_TURNIP_BLOCKED)
            .remove(PrefsStore.KEY_HOST_TURNIP_ERR)
            .commit();
    }

    public static String hostTurnipBlockedError(Context ctx) {
        File f = hostTurnipFile(ctx);
        if (!f.isFile() || PosixFs.isSymlink(f)) return "";
        String sha = memoizedHostSha256(f);
        if (sha.isEmpty()) return "";
        SharedPreferences sp = PrefsStore.prefs(ctx);
        if (sha.equals(sp.getString(PrefsStore.KEY_HOST_TURNIP_BLOCKED, ""))) {
            String raw = sp.getString(PrefsStore.KEY_HOST_TURNIP_ERR, "");
            if ("__CRASH__".equals(raw)) return I18n.t(S.distro_turnip_blocked_crash);
            if ("__LOAD__".equals(raw)) return I18n.t(S.distro_turnip_load_failed);
            return raw.isEmpty() ? I18n.t(S.distro_turnip_blocked_default) : raw;
        }
        return sha.equals(sp.getString(PrefsStore.KEY_HOST_TURNIP_PENDING, "")) ? I18n.t(S.distro_turnip_blocked_crash) : "";
    }

    /** Persists a synchronous pending marker before dlopen so a native crash trips the circuit breaker next launch. */
    public static HostTurnipAttempt beginHostTurnipLoad(Context ctx) {
        File f = hostTurnipFile(ctx);
        if (!f.isFile() || PosixFs.isSymlink(f)) {
            if (PrefsStore.prefs(ctx).contains(PrefsStore.KEY_HOST_TURNIP_PENDING)) {
                PrefsStore.prefs(ctx).edit().remove(PrefsStore.KEY_HOST_TURNIP_PENDING).commit();
            }
            return null;
        }
        String sha = PosixFs.fileSha256(f);
        if (sha.isEmpty()) return null;
        SharedPreferences sp = PrefsStore.prefs(ctx);
        if (sha.equals(sp.getString(PrefsStore.KEY_HOST_TURNIP_PENDING, ""))) {
            sp.edit().remove(PrefsStore.KEY_HOST_TURNIP_PENDING)
                .putString(PrefsStore.KEY_HOST_TURNIP_BLOCKED, sha)
                .putString(PrefsStore.KEY_HOST_TURNIP_ERR, "__CRASH__").commit();
            return new HostTurnipAttempt(null, sha, true);
        }
        if (sha.equals(sp.getString(PrefsStore.KEY_HOST_TURNIP_BLOCKED, ""))) {
            return new HostTurnipAttempt(null, sha, false);
        }
        sp.edit().putString(PrefsStore.KEY_HOST_TURNIP_PENDING, sha).commit();
        return new HostTurnipAttempt(f.getAbsolutePath(), sha, false);
    }

    public static void finishHostTurnipLoad(Context ctx, String sha, boolean loaded, String err) {
        if (sha == null || sha.isEmpty()) return;
        SharedPreferences.Editor ed = PrefsStore.prefs(ctx).edit().remove(PrefsStore.KEY_HOST_TURNIP_PENDING);
        if (loaded) {
            ed.remove(PrefsStore.KEY_HOST_TURNIP_BLOCKED).remove(PrefsStore.KEY_HOST_TURNIP_ERR);
        } else {
            String msg = (err != null && !err.trim().isEmpty()) ? err.trim() : "__LOAD__";
            ed.putString(PrefsStore.KEY_HOST_TURNIP_BLOCKED, sha).putString(PrefsStore.KEY_HOST_TURNIP_ERR, msg);
        }
        ed.commit();
    }

    /* ======================== 1b. SYSTEM VULKAN CIRCUIT BREAKER & ELIGIBILITY ======================== */

    private static String sysVkBuildPrefix() {
        String fp = Build.FINGERPRINT != null ? Build.FINGERPRINT.trim() : "unknown";
        return (fp.isEmpty() ? "unknown" : fp) + "|";
    }

    public static String extractProbeDriverVer(String probeSummary) {
        if (probeSummary == null || probeSummary.isEmpty()) return "unknown";
        for (String tok : probeSummary.trim().split("\\s+")) {
            if (tok.startsWith("drv=") && tok.length() > 4) {
                return tok.substring(4);
            }
        }
        return "unknown";
    }

    public static String sysVkFingerprint(String probeSummary) {
        return sysVkBuildPrefix() + extractProbeDriverVer(probeSummary);
    }

    public static void resetHostSysVkBreaker(Context ctx) {
        synchronized (HOST_SYSVK_LOCK) {
            sysVkOpInFlight = false;
            PrefsStore.prefs(ctx).edit()
                .remove(PrefsStore.KEY_HOST_SYSVK_PENDING)
                .remove(PrefsStore.KEY_HOST_SYSVK_BLOCKED_FP)
                .remove(PrefsStore.KEY_HOST_SYSVK_BLOCKED_ERR)
                .commit();
        }
    }

    public static String hostSysVkBlockedError(Context ctx) {
        if (ctx == null) return "";
        SharedPreferences sp = PrefsStore.prefs(ctx);
        String prefix = sysVkBuildPrefix();
        String blockedFp = sp.getString(PrefsStore.KEY_HOST_SYSVK_BLOCKED_FP, "");
        if (!blockedFp.isEmpty() && blockedFp.startsWith(prefix)) {
            String raw = sp.getString(PrefsStore.KEY_HOST_SYSVK_BLOCKED_ERR, "");
            if ("__CRASH__".equals(raw)) return I18n.t(S.distro_turnip_blocked_crash);
            if ("__LOAD__".equals(raw)) return I18n.t(S.distro_turnip_load_failed);
            return raw.isEmpty() ? I18n.t(S.distro_turnip_blocked_default) : raw;
        }
        if (!sysVkOpInFlight) {
            String pending = sp.getString(PrefsStore.KEY_HOST_SYSVK_PENDING, "");
            if (!pending.isEmpty() && pending.startsWith(prefix)) {
                return I18n.t(S.distro_turnip_blocked_crash);
            }
        }
        return "";
    }

    /** Guards System Vulkan probing so a SIGSEGV in vendor libvulkan.so trips the independent SysVk breaker. */
    public static HostSysVkAttempt beginHostSysVkProbe(Context ctx) {
        synchronized (HOST_SYSVK_LOCK) {
            SharedPreferences sp = PrefsStore.prefs(ctx);
            String prefix = sysVkBuildPrefix();
            String probeFp = prefix + "probe";
            String pending = sp.getString(PrefsStore.KEY_HOST_SYSVK_PENDING, "");
            if (!pending.isEmpty() && pending.startsWith(prefix)) {
                sysVkOpInFlight = false;
                sp.edit().remove(PrefsStore.KEY_HOST_SYSVK_PENDING)
                    .putString(PrefsStore.KEY_HOST_SYSVK_BLOCKED_FP, pending)
                    .putString(PrefsStore.KEY_HOST_SYSVK_BLOCKED_ERR, "__CRASH__")
                    .commit();
                return new HostSysVkAttempt(false, pending, true);
            }
            String blockedFp = sp.getString(PrefsStore.KEY_HOST_SYSVK_BLOCKED_FP, "");
            if (probeFp.equals(blockedFp)) {
                return new HostSysVkAttempt(false, probeFp, false);
            }
            sysVkOpInFlight = true;
            sp.edit().putString(PrefsStore.KEY_HOST_SYSVK_PENDING, probeFp).commit();
            return new HostSysVkAttempt(true, probeFp, false);
        }
    }

    /** Clears pending marker after a crash-free read-only diagnostic probe (without affecting blocked state). */
    public static void finishHostSysVkProbe(Context ctx) {
        synchronized (HOST_SYSVK_LOCK) {
            SharedPreferences sp = PrefsStore.prefs(ctx);
            String probeFp = sysVkBuildPrefix() + "probe";
            if (probeFp.equals(sp.getString(PrefsStore.KEY_HOST_SYSVK_PENDING, ""))) {
                sp.edit().remove(PrefsStore.KEY_HOST_SYSVK_PENDING).commit();
            }
            sysVkOpInFlight = false;
        }
    }

    /**
     * Serializes read-only System Vulkan probing against WaylandServer startup and concurrent
     * diagnostic exports so an in-flight probe never falsely trips KEY_HOST_SYSVK_PENDING.
     */
    public static String probeSystemVulkanGuarded(Context ctx) {
        if (ctx == null) return "";
        synchronized (HOST_SYSVK_LOCK) {
            if (!hostSysVkBlockedError(ctx).isEmpty()) {
                return "skipped (sysvk breaker tripped)";
            }
            HostSysVkAttempt probeAtt = beginHostSysVkProbe(ctx);
            if (!probeAtt.allowed) {
                return "skipped (sysvk breaker tripped)";
            }
            try {
                return WaylandServer.probeSystemVulkan();
            } catch (Throwable ignored) {
                return "";
            } finally {
                finishHostSysVkProbe(ctx);
            }
        }
    }

    public static HostSysVkAttempt beginHostSysVkLoad(Context ctx, String fp) {
        synchronized (HOST_SYSVK_LOCK) {
            String normFp = (fp != null && !fp.isEmpty()) ? fp : (sysVkBuildPrefix() + "unknown");
            SharedPreferences sp = PrefsStore.prefs(ctx);
            String blockedFp = sp.getString(PrefsStore.KEY_HOST_SYSVK_BLOCKED_FP, "");
            if (normFp.equals(blockedFp)) {
                sysVkOpInFlight = false;
                sp.edit().remove(PrefsStore.KEY_HOST_SYSVK_PENDING).commit();
                return new HostSysVkAttempt(false, normFp, false);
            }
            sysVkOpInFlight = true;
            sp.edit().putString(PrefsStore.KEY_HOST_SYSVK_PENDING, normFp).commit();
            return new HostSysVkAttempt(true, normFp, false);
        }
    }

    public static void finishHostSysVkLoad(Context ctx, String fp, boolean loaded, String err) {
        synchronized (HOST_SYSVK_LOCK) {
            SharedPreferences.Editor ed = PrefsStore.prefs(ctx).edit().remove(PrefsStore.KEY_HOST_SYSVK_PENDING);
            if (loaded) {
                ed.remove(PrefsStore.KEY_HOST_SYSVK_BLOCKED_FP).remove(PrefsStore.KEY_HOST_SYSVK_BLOCKED_ERR);
            } else {
                String normFp = (fp != null && !fp.isEmpty()) ? fp : (sysVkBuildPrefix() + "unknown");
                String msg = (err != null && !err.trim().isEmpty()) ? err.trim() : "__LOAD__";
                ed.putString(PrefsStore.KEY_HOST_SYSVK_BLOCKED_FP, normFp)
                    .putString(PrefsStore.KEY_HOST_SYSVK_BLOCKED_ERR, msg);
            }
            ed.commit();
            sysVkOpInFlight = false;
        }
    }

    /** Cold-start safe check (no libwlbridge.so load) for Android system Vulkan availability. */
    public static boolean hasSystemVulkanFeature(Context ctx) {
        if (!"arm64-v8a".equals(InstanceProvisioner.deviceAbi())) return false;
        if (ctx != null) {
            try {
                PackageManager pm = ctx.getApplicationContext().getPackageManager();
                if (pm != null && pm.hasSystemFeature(PackageManager.FEATURE_VULKAN_HARDWARE_LEVEL)) {
                    return true;
                }
            } catch (Throwable ignored) {}
        }
        return new File("/system/lib64/libvulkan.so").isFile();
    }

    /** UI-safe check: only supported non-Turnip families (e.g. Mali/PanVK) silently use System Vulkan in "auto". */
    public static boolean isAutoSysVkEligible(Context ctx) {
        if (!"arm64-v8a".equals(InstanceProvisioner.deviceAbi())) return false;
        String cachedGpu = GpuDeviceProbe.cachedGpuRenderer();
        TurnipLogic.DeviceRecommendation rec = GpuDeviceProbe.probeRecommendation(ctx, cachedGpu);
        return TurnipLogic.isAutoSysVkEligible(cachedGpu, rec);
    }

    /** Background-thread check used in WaylandServer.startInternal(): probes GL_RENDERER first, fail-closed on Adreno/unknown. */
    public static boolean isAutoSysVkEligibleForStart(Context ctx) {
        if (!"arm64-v8a".equals(InstanceProvisioner.deviceAbi())) return false;
        String gpu = "";
        try { gpu = GpuDeviceProbe.probeGpuRenderer(); } catch (Throwable ignored) {}
        TurnipLogic.DeviceRecommendation rec = GpuDeviceProbe.probeRecommendation(ctx, gpu);
        return TurnipLogic.isAutoSysVkEligible(gpu, rec) && hasSystemVulkanFeature(ctx);
    }

    /** UI-safe check: whether {@code auto} mode should try System Vulkan before an installed custom Host PanVK ICD. */
    public static boolean shouldPreferSysVkBeforeCustomHost(Context ctx, String hostMode) {
        return shouldPreferSysVkBeforeCustomHostInternal(ctx, hostMode, false);
    }

    /** Background-thread check used in WaylandServer.startInternal() (never acquires HOST_SYSVK_LOCK or NIX_LOCK). */
    public static boolean shouldPreferSysVkBeforeCustomHostForStart(Context ctx, String hostMode) {
        return shouldPreferSysVkBeforeCustomHostInternal(ctx, hostMode, true);
    }

    private static boolean shouldPreferSysVkBeforeCustomHostInternal(Context ctx, String hostMode, boolean probeGpu) {
        if (ctx == null || !GuestConfigLogic.HOST_GPU_MODE_AUTO.equals(hostMode)) return false;
        File f = hostTurnipFile(ctx);
        if (f == null || !f.isFile() || PosixFs.isSymlink(f)) return false;
        TurnipMeta meta = getHostTurnipMeta(ctx, f);
        String fam = (meta != null && !meta.family.isEmpty())
            ? meta.family : TurnipLogic.inferFamilyFromFileName(f.getName());
        String variant = meta != null ? meta.variant : "";
        String fileName = f.getName();
        String metaLabel = meta != null ? meta.label : "";
        String metaAsset = meta != null ? meta.asset : "";
        /* Fast-path skip before EGL probe when installed custom Host ICD is not PanVK/Mali. */
        if (!TurnipLogic.isPanvkHostDriver(fam, variant, fileName)
                && !TurnipLogic.isPanvkHostDriver("", metaLabel, metaAsset)) {
            return false;
        }
        boolean autoSysVkEligible = probeGpu
            ? isAutoSysVkEligibleForStart(ctx)
            : (isAutoSysVkEligible(ctx) && hasSystemVulkanFeature(ctx));
        return TurnipLogic.shouldPreferSysVkBeforeCustomHost(hostMode, autoSysVkEligible, fam, variant, fileName)
            || TurnipLogic.shouldPreferSysVkBeforeCustomHost(hostMode, autoSysVkEligible, "", metaLabel, metaAsset);
    }

    /* ======================== 2. GROUND-TRUTH GUEST DRIVER & GPU PROBING ======================== */

    /**
     * Scans {@code /run/opengl-driver/share/vulkan/icd.d/*.json}, resolving each file's individual
     * symlink target so stock Mesa JSONs inside an Oronix {@code buildEnv} are never misidentified.
     */
    public static TurnipLogic.ResolvedGuestIcd resolveBuiltInGuestIcd(Context ctx, File rootfs) {
        if (rootfs == null || !rootfs.isDirectory()) return null;
        if (ctx != null) SharedNixStore.sharedNixDir(ctx);
        File nixDir = new File(rootfs, "nix/var/nix/db").isDirectory() ? null : GuestPathResolver.getSharedNixDir();
        File icdDir = GuestPathResolver.resolveGuestPath(rootfs, InstanceProvisioner.DEFAULT_VK_ICD_DIR);
        if (icdDir == null || !icdDir.isDirectory()) return null;
        File[] files = icdDir.listFiles();
        if (files == null || files.length == 0) return null;

        File gpuMarker = GuestPathResolver.resolveGuestPath(rootfs, InstanceProvisioner.DEFAULT_VK_GPU_MARKER);
        if (gpuMarker == null || !gpuMarker.isFile()) {
            gpuMarker = new File(icdDir, TurnipLogic.ORONIX_GPU_MARKER_NAME);
        }
        String gpuMarkerContent = (gpuMarker != null && gpuMarker.isFile() && gpuMarker.length() <= 1024)
            ? PosixFs.readTrimmed(gpuMarker) : "";

        File legacyMarker = GuestPathResolver.resolveGuestPath(rootfs, InstanceProvisioner.DEFAULT_VK_ICD_MARKER);
        boolean hasLegacyMarker = (legacyMarker != null && legacyMarker.exists())
            || new File(icdDir, TurnipLogic.ORONIX_TURNIP_MARKER_NAME).exists();

        List<TurnipLogic.IcdCandidate> candidates = new ArrayList<>();
        for (File f : files) {
            if (f == null) continue;
            String name = f.getName();
            if (name == null || !name.endsWith(".json")) continue;
            String guestPath = InstanceProvisioner.DEFAULT_VK_ICD_DIR + "/" + name;
            String resolvedVirtual = GuestPathResolver.resolveVirtualGuestPath(rootfs, nixDir, guestPath);
            if (resolvedVirtual == null || resolvedVirtual.isEmpty()) continue;
            File resolvedFile = GuestPathResolver.mapGuestPath(rootfs, nixDir, resolvedVirtual);
            if (resolvedFile == null || !resolvedFile.isFile()) continue;
            String json = (resolvedFile.length() > 0 && resolvedFile.length() <= 8192)
                ? PosixFs.readTrimmed(resolvedFile) : "";
            candidates.add(new TurnipLogic.IcdCandidate(name, guestPath, resolvedVirtual, json));
        }
        return TurnipLogic.selectOronixGuestIcd(candidates, gpuMarkerContent, hasLegacyMarker);
    }

    public static boolean hasBuiltInGuestTurnip(Context ctx, File rootfs) {
        return resolveBuiltInGuestIcd(ctx, rootfs) != null;
    }

    /**
     * Reads the shared Global Default Guest GPU driver pinned at
     * {@link NixCommonLogic#DEFAULT_OPENGL_DRIVER_GCROOT_NAME} (never acquires {@code NIX_LOCK}).
     */
    public static TurnipLogic.InstalledGuestInfo readGlobalDefaultGuestDriver(Context ctx) {
        if (ctx == null) return null;
        String target = SharedNixStore.readSharedGcRoot(ctx, NixCommonLogic.DEFAULT_OPENGL_DRIVER_GCROOT_NAME);
        if (target.isEmpty() || !sharedStorePathExists(ctx, target)) return null;
        return TurnipLogic.parseInstalledGuestTurnipFromStorePath(target);
    }

    /**
     * Reads an instance's own per-instance Guest GPU driver from its {@code opengl-driver} GC root
     * without falling back to the global default or recursing into {@code effectiveGuestGpuMode}.
     */
    public static TurnipLogic.InstalledGuestInfo readPerInstanceGuestDriver(Context ctx, Instance inst) {
        if (ctx == null || inst == null || inst.id == null || inst.id.isEmpty()) return null;
        File gcLink = new File(SharedNixStore.sharedNixDir(ctx),
            "var/nix/gcroots/oronix/" + SharedNixStore.safeNixId(inst.id) + "/opengl-driver");
        String target = PosixFs.readlinkOrNull(gcLink);
        if (target != null && !target.isEmpty()) {
            if (!NixCommonLogic.isValidStorePath(target) || !sharedStorePathExists(ctx, target)) {
                return null;
            }
            return TurnipLogic.parseInstalledGuestTurnipFromStorePath(target);
        }
        String stateTarget = PosixFs.readlinkOrNull(
            new File(inst.rootfsDir(), "root/.local/state/oronix/opengl-driver"));
        if (stateTarget != null && NixCommonLogic.isValidStorePath(stateTarget)) {
            File resolved = GuestPathResolver.resolveGuestPath(inst.rootfsDir(), stateTarget);
            if (resolved == null || !resolved.exists()) return null;
            return TurnipLogic.parseInstalledGuestTurnipFromStorePath(stateTarget);
        }
        return null;
    }

    private static boolean sharedStorePathExists(Context ctx, String storePath) {
        String sub = MirrorLogic.mapGuestNixSubpath(storePath);
        return sub != null && !sub.isEmpty() && new File(SharedNixStore.sharedNixDir(ctx), sub).exists();
    }

    /** Returns true when {@code inst} has an explicit per-instance Guest GPU driver pinned. */
    public static boolean hasPerInstanceGuestDriver(Context ctx, Instance inst) {
        return readPerInstanceGuestDriver(ctx, inst) != null;
    }

    public static TurnipLogic.InstalledGuestInfo readInstalledGuestTurnip(Context ctx, Instance inst) {
        if (ctx == null || inst == null) return null;
        String mode = inst.effectiveGuestGpuMode(ctx);
        if (GuestConfigLogic.GUEST_GPU_MODE_MESA.equals(mode)) {
            return null;
        }
        if (GuestConfigLogic.GUEST_GPU_MODE_DEFAULT.equals(mode)) {
            TurnipLogic.InstalledGuestInfo g = readGlobalDefaultGuestDriver(ctx);
            return g != null ? g.withFromGlobalDefault(true) : null;
        }
        TurnipLogic.InstalledGuestInfo p = readPerInstanceGuestDriver(ctx, inst);
        if (p != null) return p;
        TurnipLogic.ResolvedGuestIcd builtIn = resolveBuiltInGuestIcd(ctx, inst.rootfsDir());
        return builtIn != null ? new TurnipLogic.InstalledGuestInfo(builtIn.family, "", "local", false) : null;
    }

    public static int countInstancesWithGuestTurnip(Context ctx, List<Instance> instances) {
        if (ctx == null || instances == null || instances.isEmpty()) return 0;
        int n = 0;
        for (Instance inst : instances) if (readInstalledGuestTurnip(ctx, inst) != null) n++;
        return n;
    }

    public static String detectInstanceDriverFamily(Context ctx, Instance inst) {
        if (ctx == null || inst == null) return TurnipLogic.FAMILY_TURNIP;
        String custom = (inst.vkIcd != null ? inst.vkIcd : PrefsStore.getVkIcd(ctx)).trim();
        if (!custom.isEmpty()) return TurnipLogic.inferFamilyFromFileName(custom);
        TurnipLogic.InstalledGuestInfo gi = readInstalledGuestTurnip(ctx, inst);
        if (gi != null && !gi.family.isEmpty()) return gi.family;
        File rf = inst.rootfsDir();
        if (rf.isDirectory()) {
            SharedNixStore.sharedNixDir(ctx);
            File panFb = GuestPathResolver.resolveGuestPath(rf, InstanceProvisioner.FALLBACK_PANVK_ICD);
            if (panFb != null && panFb.isFile()) return TurnipLogic.FAMILY_PANVK;
        }
        String hostFam = activeHostDriverFamily(ctx);
        return !hostFam.isEmpty() ? hostFam : TurnipLogic.FAMILY_TURNIP;
    }

    public static String detectGlobalDriverFamily(Context ctx, List<Instance> instances) {
        if (ctx == null) return TurnipLogic.FAMILY_TURNIP;
        TurnipLogic.InstalledGuestInfo globalDef = readGlobalDefaultGuestDriver(ctx);
        if (globalDef != null && !globalDef.family.isEmpty()) {
            return globalDef.family;
        }
        if (instances != null) {
            boolean sawTurnip = false;
            for (Instance inst : instances) {
                TurnipLogic.InstalledGuestInfo gi = readInstalledGuestTurnip(ctx, inst);
                if (gi != null) {
                    if (TurnipLogic.FAMILY_PANVK.equals(gi.family)) return TurnipLogic.FAMILY_PANVK;
                    sawTurnip = true;
                }
            }
            if (sawTurnip) return TurnipLogic.FAMILY_TURNIP;
        }
        String custom = PrefsStore.getVkIcd(ctx);
        if (!custom.isEmpty()) return TurnipLogic.inferFamilyFromFileName(custom);
        String hostFam = activeHostDriverFamily(ctx);
        if (!hostFam.isEmpty()) return hostFam;
        TurnipLogic.DeviceRecommendation rec = GpuDeviceProbe.probeRecommendation(ctx, GpuDeviceProbe.cachedGpuRenderer());
        if (rec.isSupported() && !rec.family.isEmpty()) return rec.family;
        return TurnipLogic.FAMILY_TURNIP;
    }

    public static TurnipLogic.HostGpuState probeHostGpuState(Context ctx) {
        String mode = PrefsStore.getHostGpuMode(ctx);
        if (GuestConfigLogic.HOST_GPU_MODE_OFF.equals(mode)) {
            return TurnipLogic.HostGpuState.MISSING;
        }
        File hostFile = hostTurnipFile(ctx);
        boolean hasCustom = hostFile.isFile() && !PosixFs.isSymlink(hostFile) && hostFile.length() > 0;
        boolean customAllowed = GuestConfigLogic.HOST_GPU_MODE_AUTO.equals(mode)
            || GuestConfigLogic.HOST_GPU_MODE_CUSTOM.equals(mode);
        boolean sysAllowed = GuestConfigLogic.HOST_GPU_MODE_SYSTEM.equals(mode)
            || (GuestConfigLogic.HOST_GPU_MODE_AUTO.equals(mode) && isAutoSysVkEligible(ctx));
        boolean customReady = customAllowed && hasCustom && hostTurnipBlockedError(ctx).isEmpty();
        boolean customBlocked = customAllowed && hasCustom && !hostTurnipBlockedError(ctx).isEmpty();
        boolean hasSys = sysAllowed && hasSystemVulkanFeature(ctx);
        boolean sysReady = hasSys && hostSysVkBlockedError(ctx).isEmpty();
        boolean sysBlocked = hasSys && !hostSysVkBlockedError(ctx).isEmpty();

        if (WaylandServer.isRunning()) {
            if (WaylandServer.isGpuAvailable()) return TurnipLogic.HostGpuState.ACTIVE_DMABUF;
            if (customBlocked || sysBlocked) return TurnipLogic.HostGpuState.BLOCKED;
            if (customReady || sysReady) return TurnipLogic.HostGpuState.RUNTIME_FAILED;
            return TurnipLogic.HostGpuState.MISSING;
        }
        if (customReady || sysReady) return TurnipLogic.HostGpuState.READY_IDLE;
        if (customBlocked || sysBlocked) return TurnipLogic.HostGpuState.BLOCKED;
        return TurnipLogic.HostGpuState.MISSING;
    }

    static TurnipLogic.GuestTurnipSource probeGuestTurnipSource(Context ctx, Instance inst) {
        if (inst == null) return TurnipLogic.GuestTurnipSource.NONE;
        String custom = (inst.vkIcd != null ? inst.vkIcd : PrefsStore.getVkIcd(ctx)).trim();
        if (!custom.isEmpty()) return TurnipLogic.GuestTurnipSource.CUSTOM_ICD;
        if (readInstalledGuestTurnip(ctx, inst) != null) return TurnipLogic.GuestTurnipSource.FLAKE_TURNIP;
        File rf = inst.rootfsDir();
        if (rf.isDirectory()) {
            SharedNixStore.sharedNixDir(ctx);
            File fb = GuestPathResolver.resolveGuestPath(rf, InstanceProvisioner.FALLBACK_VK_ICD);
            if (fb != null && fb.isFile()) return TurnipLogic.GuestTurnipSource.CUSTOM_ICD;
            File panFb = GuestPathResolver.resolveGuestPath(rf, InstanceProvisioner.FALLBACK_PANVK_ICD);
            if (panFb != null && panFb.isFile()) return TurnipLogic.GuestTurnipSource.CUSTOM_ICD;
        }
        return TurnipLogic.GuestTurnipSource.NONE;
    }

    public static TurnipLogic.VariantMismatch evaluateInstanceVariantMismatch(
            Context ctx, Instance inst, TurnipLogic.DeviceRecommendation rec) {
        return evaluateInstanceVariantMismatch(ctx, inst, rec, null);
    }

    /**
     * Evaluates Host/Guest/recommended variant mismatch for an instance.
     * Never acquires {@link SharedNixStore#NIX_LOCK} (maintains lock ordering).
     */
    public static TurnipLogic.VariantMismatch evaluateInstanceVariantMismatch(
            Context ctx, Instance inst,
            TurnipLogic.DeviceRecommendation rec,
            TurnipLogic.DriverCatalog catalog) {
        if (ctx == null) return TurnipLogic.VariantMismatch.NONE;
        InstalledHostInfo host = readActiveHostDriver(ctx);
        String hostFam = host != null ? host.family : "";
        String hostVar = host != null ? host.variant : "";
        String guestFam = "";
        String guestVar = "";
        if (inst != null) {
            String customIcd = (inst.vkIcd != null ? inst.vkIcd : PrefsStore.getVkIcd(ctx)).trim();
            if (customIcd.isEmpty()) {
                TurnipLogic.InstalledGuestInfo gi = readInstalledGuestTurnip(ctx, inst);
                if (gi != null) {
                    String gv = gi.variantName(catalog);
                    if (!gv.isEmpty()) {
                        guestFam = gi.family;
                        guestVar = gv;
                    }
                }
            }
        }
        return TurnipLogic.evaluateVariantMismatch(rec, hostFam, hostVar, guestFam, guestVar);
    }

    public static TurnipLogic.GpuState classifyInstanceGpu(Context ctx, Instance inst) {
        if (inst == null) return TurnipLogic.GpuState.SW_SHM;
        TurnipLogic.GuestTurnipSource guest = probeGuestTurnipSource(ctx, inst);
        boolean builtIn = (guest == TurnipLogic.GuestTurnipSource.FLAKE_TURNIP)
            || (!GuestConfigLogic.GUEST_GPU_MODE_MESA.equals(inst.effectiveGuestGpuMode(ctx))
                && hasBuiltInGuestTurnip(ctx, inst.rootfsDir()));
        return TurnipLogic.classifyInstanceGpu(probeHostGpuState(ctx), guest, builtIn, inst.effectiveZink(ctx));
    }

    public static TurnipLogic.GpuState classifyGlobalGpu(Context ctx, List<Instance> instances) {
        boolean hasGlobalCustom = !PrefsStore.getVkIcd(ctx).isEmpty();
        boolean anyReady = false;
        if (instances != null) {
            for (Instance inst : instances) {
                if (inst == null) continue;
                if (probeGuestTurnipSource(ctx, inst) != TurnipLogic.GuestTurnipSource.NONE
                        || (!GuestConfigLogic.GUEST_GPU_MODE_MESA.equals(inst.effectiveGuestGpuMode(ctx))
                            && hasBuiltInGuestTurnip(ctx, inst.rootfsDir()))) {
                    anyReady = true;
                    break;
                }
            }
        }
        return TurnipLogic.classifyGlobalGpu(probeHostGpuState(ctx), hasGlobalCustom, anyReady, PrefsStore.isZinkEnabled(ctx));
    }
}
