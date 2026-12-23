package today.honkai.oronix;

import android.content.Context;
import android.content.SharedPreferences;
import android.system.ErrnoException;
import android.system.Os;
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
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipFile;
import org.json.JSONObject;

/**
 * Host Turnip (Android Bionic) atomic storage, ELF/ZIP validation, crash circuit breaker,
 * and ground-truth Guest Turnip Nix GC-root probing extracted from {@link Distro}.
 */
final class TurnipStore {
    private static final String HOST_TURNIP_ACTIVE_FILE = "active-host-turnip.txt";
    private static final String HOST_META_KEY = Distro.KEY_TURNIP_META_PREFIX + "host";
    /* Lock invariant: HOST_TURNIP_LOCK lives on TurnipStore and is NEVER nested inside Distro.NIX_LOCK. */
    private static final Object HOST_TURNIP_LOCK = new Object();

    private TurnipStore() {}

    /* ======================== 1. HOST TURNIP STORAGE & CIRCUIT BREAKER ======================== */

    static File hostTurnipDir(Context ctx) {
        return new File(ctx.getApplicationContext().getFilesDir(), "turnip-host");
    }

    static File hostTurnipFile(Context ctx) {
        File dir = hostTurnipDir(ctx);
        synchronized (HOST_TURNIP_LOCK) {
            String activeName = Distro.readTrimmed(new File(dir, HOST_TURNIP_ACTIVE_FILE));
            if (TurnipLogic.isSafeHostTurnipFileName(activeName)) {
                File active = new File(dir, activeName);
                if (active.isFile() && !Distro.isSymlink(active)) return active;
            }
            File legacy = new File(dir, "libvulkan_freedreno.so");
            if (legacy.isFile() && !Distro.isSymlink(legacy)) {
                String sha = Distro.fileSha256(legacy);
                String hashedName = TurnipLogic.hostTurnipFileName(sha);
                if (!hashedName.equals("libvulkan_freedreno.so")) {
                    File hashed = new File(dir, hashedName);
                    try {
                        if (hashed.isFile() && !Distro.isSymlink(hashed) && sha.equals(Distro.fileSha256(hashed))) {
                            legacy.delete();
                        } else {
                            Os.rename(legacy.getPath(), hashed.getPath());
                        }
                        writeActiveHostTurnipName(dir, hashedName);
                        return hashed;
                    } catch (Throwable ignored) {}
                }
            }
            return legacy;
        }
    }

    private static void writeActiveHostTurnipName(File dir, String fileName) throws IOException {
        File target = new File(dir, HOST_TURNIP_ACTIVE_FILE);
        File tmp = new File(dir, "." + HOST_TURNIP_ACTIVE_FILE + "." + Distro.TMP_SEQ.incrementAndGet() + ".tmp");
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

    private static File commitHostTurnipStaged(Context app, File stage) throws IOException {
        File dir = hostTurnipDir(app);
        String sha = Distro.fileSha256(stage);
        if (sha.isEmpty()) throw new IOException(I18n.t(S.distro_err_write_driver, "sha256 failed"));
        String hashedName = TurnipLogic.hostTurnipFileName(sha);
        File dst = new File(dir, hashedName);
        synchronized (HOST_TURNIP_LOCK) {
            try { Os.rename(stage.getPath(), dst.getPath()); }
            catch (ErrnoException e) { throw new IOException(I18n.t(S.distro_err_write_driver, e.getMessage()), e); }
            writeActiveHostTurnipName(dir, hashedName);
            File[] files = dir.listFiles();
            if (files != null) {
                for (File f : files) {
                    if (f != null && !hashedName.equals(f.getName())
                            && f.getName().startsWith("libvulkan_freedreno") && f.getName().endsWith(".so")) {
                        f.delete();
                    }
                }
            }
            return dst;
        }
    }

    static Distro.TurnipMeta getHostTurnipMeta(Context ctx) {
        return getHostTurnipMeta(ctx, hostTurnipFile(ctx));
    }

    static Distro.TurnipMeta getHostTurnipMeta(Context ctx, File f) {
        if (f == null || !f.isFile() || Distro.isSymlink(f)) return null;
        return getHostTurnipMetaForSha(ctx, Distro.fileSha256(f));
    }

    private static Distro.TurnipMeta getHostTurnipMetaForSha(Context ctx, String fileSha) {
        if (fileSha == null || fileSha.isEmpty()) return null;
        String raw = Distro.prefs(ctx).getString(HOST_META_KEY, "");
        if (raw.isEmpty()) return null;
        try {
            JSONObject o = new JSONObject(raw);
            if (!fileSha.equals(o.optString("sha", ""))) return null;
            return new Distro.TurnipMeta(o.optString("repo", ""), o.optString("tag", ""),
                o.optString("asset", ""), o.optString("variant", ""), o.optString("label", ""), fileSha);
        } catch (Throwable ignored) {
            return null;
        }
    }

    static String hostTurnipSummary(File f) {
        if (f == null || !f.isFile() || Distro.isSymlink(f)) return "";
        String sha = Distro.fileSha256(f);
        return InstanceStore.formatBytes(f.length()) + (sha.length() >= 8 ? (" · SHA-256 " + sha.substring(0, 8)) : "");
    }

    static String hostTurnipSummaryWithMeta(Context ctx) {
        File f = hostTurnipFile(ctx);
        if (f == null || !f.isFile() || Distro.isSymlink(f)) return "";
        String sha = Distro.fileSha256(f);
        String base = InstanceStore.formatBytes(f.length()) + (sha.length() >= 8 ? (" · SHA-256 " + sha.substring(0, 8)) : "");
        Distro.TurnipMeta meta = getHostTurnipMetaForSha(ctx, sha);
        String name = meta != null ? meta.displayName() : "";
        return name.isEmpty() ? base : (name + " · " + base);
    }

    private static void importHostTurnipFile(InputStream in, File dst) throws IOException {
        if (in == null) throw new IOException(I18n.t(S.distro_err_open_file));
        File parent = dst.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
            throw new IOException(I18n.t(S.distro_err_create_dir, parent.getPath()));
        }
        File tmp = new File(parent, dst.getName() + "." + Distro.TMP_SEQ.incrementAndGet() + ".tmp");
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
            String err = TurnipLogic.validateHostTurnipElf(head, headLen);
            if (err != null) throw new IOException(err);
            try { Os.chmod(tmp.getPath(), 0444); } catch (Throwable ignored) {}
            try { Os.rename(tmp.getPath(), dst.getPath()); }
            catch (ErrnoException e) { throw new IOException(I18n.t(S.distro_err_write_driver, e.getMessage()), e); }
            committed = true;
        } finally {
            if (!committed) tmp.delete();
        }
    }

    private static String extractHostTurnipZip(File zipFile, File dst) throws IOException {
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
            try (InputStream in = zf.getInputStream(soEntry)) { importHostTurnipFile(in, dst); }
            return metaName;
        } catch (ZipException e) {
            throw new IOException(I18n.t(S.distro_err_zip_invalid), e);
        }
    }

    private static File prepareHostStage(Context app) throws IOException {
        if (!"arm64-v8a".equals(Distro.deviceAbi())) {
            throw new IOException(I18n.t(S.distro_err_host_turnip_abi, Distro.deviceAbi()));
        }
        File dir = hostTurnipDir(app);
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException(I18n.t(S.distro_err_create_dir, dir.getPath()));
        return new File(dir, "libvulkan_freedreno.stage." + Distro.TMP_SEQ.incrementAndGet() + ".tmp");
    }

    private static void finalizeHostInstall(Context app, File dst, Distro.TurnipMeta meta) {
        String sha = Distro.fileSha256(dst);
        SharedPreferences.Editor ed = Distro.prefs(app).edit();
        if (meta != null && !sha.isEmpty()) {
            try {
                Distro.TurnipMeta m = meta.withSha(sha);
                ed.putString(HOST_META_KEY, new JSONObject()
                    .put("repo", m.repo).put("tag", m.tag).put("asset", m.asset)
                    .put("variant", m.variant).put("label", m.label).put("sha", m.sha).toString());
            } catch (Throwable ignored) {}
        } else {
            ed.remove(HOST_META_KEY);
        }
        ed.remove(Distro.KEY_HOST_TURNIP_PENDING)
            .remove(Distro.KEY_HOST_TURNIP_BLOCKED)
            .remove(Distro.KEY_HOST_TURNIP_ERR)
            .commit();
    }

    /** Imports a local Host Turnip .so or .zip archive (auto-detected by magic bytes). */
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
            if (MirrorLogic.isZipHeader(magic, got)) {
                File tmpZip = new File(stage.getParentFile(), stage.getName() + "." + Distro.TMP_SEQ.incrementAndGet() + ".zip.tmp");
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
                    String metaName = extractHostTurnipZip(tmpZip, stage);
                    if (!metaName.isEmpty()) label = metaName;
                } finally {
                    tmpZip.delete();
                }
            } else {
                importHostTurnipFile(pb, stage);
            }
            File finalDst = commitHostTurnipStaged(app, stage);
            committed = true;
            finalizeHostInstall(app, finalDst, label.isEmpty() ? null : new Distro.TurnipMeta("", "", "", "", label, ""));
        } finally {
            if (!committed) stage.delete();
        }
    }

    static void importHostTurnipZip(Context ctx, File zipFile, Distro.TurnipMeta meta) throws IOException {
        Context app = ctx.getApplicationContext();
        File stage = prepareHostStage(app);
        boolean committed = false;
        try {
            extractHostTurnipZip(zipFile, stage);
            File finalDst = commitHostTurnipStaged(app, stage);
            committed = true;
            finalizeHostInstall(app, finalDst, meta);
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
                    if (f != null && f.getName().startsWith("libvulkan_freedreno") && f.getName().endsWith(".so")) {
                        f.delete();
                    }
                }
            }
        }
        Distro.prefs(app).edit().remove(HOST_META_KEY).apply();
        resetHostTurnipBreaker(app);
    }

    static void resetHostTurnipBreaker(Context ctx) {
        Distro.prefs(ctx).edit()
            .remove(Distro.KEY_HOST_TURNIP_PENDING)
            .remove(Distro.KEY_HOST_TURNIP_BLOCKED)
            .remove(Distro.KEY_HOST_TURNIP_ERR)
            .commit();
    }

    static String hostTurnipBlockedError(Context ctx) {
        File f = hostTurnipFile(ctx);
        if (!f.isFile() || Distro.isSymlink(f)) return "";
        String sha = Distro.fileSha256(f);
        if (sha.isEmpty()) return "";
        SharedPreferences sp = Distro.prefs(ctx);
        if (sha.equals(sp.getString(Distro.KEY_HOST_TURNIP_BLOCKED, ""))) {
            String raw = sp.getString(Distro.KEY_HOST_TURNIP_ERR, "");
            if ("__CRASH__".equals(raw)) return I18n.t(S.distro_turnip_blocked_crash);
            if ("__LOAD__".equals(raw)) return I18n.t(S.distro_turnip_load_failed);
            return raw.isEmpty() ? I18n.t(S.distro_turnip_blocked_default) : raw;
        }
        return sha.equals(sp.getString(Distro.KEY_HOST_TURNIP_PENDING, "")) ? I18n.t(S.distro_turnip_blocked_crash) : "";
    }

    /** Persists a synchronous pending marker before dlopen so a native crash trips the circuit breaker next launch. */
    static Distro.HostTurnipAttempt beginHostTurnipLoad(Context ctx) {
        File f = hostTurnipFile(ctx);
        if (!f.isFile() || Distro.isSymlink(f)) {
            if (Distro.prefs(ctx).contains(Distro.KEY_HOST_TURNIP_PENDING)) {
                Distro.prefs(ctx).edit().remove(Distro.KEY_HOST_TURNIP_PENDING).commit();
            }
            return null;
        }
        String sha = Distro.fileSha256(f);
        if (sha.isEmpty()) return null;
        SharedPreferences sp = Distro.prefs(ctx);
        if (sha.equals(sp.getString(Distro.KEY_HOST_TURNIP_PENDING, ""))) {
            sp.edit().remove(Distro.KEY_HOST_TURNIP_PENDING)
                .putString(Distro.KEY_HOST_TURNIP_BLOCKED, sha)
                .putString(Distro.KEY_HOST_TURNIP_ERR, "__CRASH__").commit();
            return new Distro.HostTurnipAttempt(null, sha, true);
        }
        if (sha.equals(sp.getString(Distro.KEY_HOST_TURNIP_BLOCKED, ""))) {
            return new Distro.HostTurnipAttempt(null, sha, false);
        }
        sp.edit().putString(Distro.KEY_HOST_TURNIP_PENDING, sha).commit();
        return new Distro.HostTurnipAttempt(f.getAbsolutePath(), sha, false);
    }

    static void finishHostTurnipLoad(Context ctx, String sha, boolean loaded, String err) {
        if (sha == null || sha.isEmpty()) return;
        SharedPreferences.Editor ed = Distro.prefs(ctx).edit().remove(Distro.KEY_HOST_TURNIP_PENDING);
        if (loaded) {
            ed.remove(Distro.KEY_HOST_TURNIP_BLOCKED).remove(Distro.KEY_HOST_TURNIP_ERR);
        } else {
            String msg = (err != null && !err.trim().isEmpty()) ? err.trim() : "__LOAD__";
            ed.putString(Distro.KEY_HOST_TURNIP_BLOCKED, sha).putString(Distro.KEY_HOST_TURNIP_ERR, msg);
        }
        ed.commit();
    }

    /* ======================== 2. GROUND-TRUTH GUEST TURNIP & GPU PROBING ======================== */

    static boolean hasBuiltInGuestTurnip(Context ctx, File rootfs) {
        if (rootfs == null || !rootfs.isDirectory()) return false;
        if (ctx != null) Distro.sharedNixDir(ctx);
        File icd = AppCatalog.resolveGuestPath(rootfs, Distro.DEFAULT_VK_ICD);
        if (icd == null || !icd.isFile()) return false;
        File siblingMarker = icd.getParentFile() != null
            ? new File(icd.getParentFile(), TurnipLogic.ORONIX_TURNIP_MARKER_NAME) : null;
        File guestMarker = AppCatalog.resolveGuestPath(rootfs, Distro.DEFAULT_VK_ICD_MARKER);
        boolean hasMarker = (siblingMarker != null && siblingMarker.exists())
            || (guestMarker != null && guestMarker.exists());
        if (TurnipLogic.isOronixTurnipIcd(hasMarker, icd.getPath(), null)) return true;
        String json = (icd.length() > 0 && icd.length() <= 8192) ? Distro.readTrimmed(icd) : "";
        return TurnipLogic.isOronixTurnipIcd(false, icd.getPath(), json);
    }

    static TurnipLogic.InstalledGuestInfo readInstalledGuestTurnip(Context ctx, Instance inst) {
        if (ctx == null || inst == null) return null;
        File gcLink = new File(Distro.sharedNixDir(ctx),
            "var/nix/gcroots/oronix/" + Distro.safeNixId(inst.id) + "/opengl-driver");
        String target = Distro.readlinkOrNull(gcLink);
        if (target == null || target.isEmpty()) {
            target = Distro.readlinkOrNull(new File(inst.rootfsDir(), "root/.local/state/oronix/opengl-driver"));
        }
        TurnipLogic.InstalledGuestInfo parsed = TurnipLogic.parseInstalledGuestTurnipFromStorePath(target);
        if (parsed != null) return parsed;
        return hasBuiltInGuestTurnip(ctx, inst.rootfsDir()) ? new TurnipLogic.InstalledGuestInfo("", "local", false) : null;
    }

    static int countInstancesWithGuestTurnip(Context ctx, List<Instance> instances) {
        if (ctx == null || instances == null || instances.isEmpty()) return 0;
        int n = 0;
        for (Instance inst : instances) if (readInstalledGuestTurnip(ctx, inst) != null) n++;
        return n;
    }

    static TurnipLogic.HostGpuState probeHostGpuState(Context ctx) {
        File hostFile = hostTurnipFile(ctx);
        boolean hasHost = hostFile.isFile() && !Distro.isSymlink(hostFile) && hostFile.length() > 0;
        if (WaylandServer.isRunning()) {
            if (WaylandServer.isGpuAvailable()) return TurnipLogic.HostGpuState.ACTIVE_DMABUF;
            if (!hasHost) return TurnipLogic.HostGpuState.MISSING;
            return hostTurnipBlockedError(ctx).isEmpty()
                ? TurnipLogic.HostGpuState.RUNTIME_FAILED : TurnipLogic.HostGpuState.BLOCKED;
        }
        if (!hasHost) return TurnipLogic.HostGpuState.MISSING;
        return hostTurnipBlockedError(ctx).isEmpty()
            ? TurnipLogic.HostGpuState.READY_IDLE : TurnipLogic.HostGpuState.BLOCKED;
    }

    static TurnipLogic.GuestTurnipSource probeGuestTurnipSource(Context ctx, Instance inst) {
        if (inst == null) return TurnipLogic.GuestTurnipSource.NONE;
        String custom = (inst.vkIcd != null ? inst.vkIcd : Distro.getVkIcd(ctx)).trim();
        if (!custom.isEmpty()) return TurnipLogic.GuestTurnipSource.CUSTOM_ICD;
        if (readInstalledGuestTurnip(ctx, inst) != null) return TurnipLogic.GuestTurnipSource.FLAKE_TURNIP;
        File rf = inst.rootfsDir();
        if (rf.isDirectory()) {
            Distro.sharedNixDir(ctx);
            File fb = AppCatalog.resolveGuestPath(rf, Distro.FALLBACK_VK_ICD);
            if (fb != null && fb.isFile()) return TurnipLogic.GuestTurnipSource.CUSTOM_ICD;
        }
        return TurnipLogic.GuestTurnipSource.NONE;
    }

    static TurnipLogic.GpuState classifyInstanceGpu(Context ctx, Instance inst) {
        if (inst == null) return TurnipLogic.GpuState.SW_SHM;
        TurnipLogic.GuestTurnipSource guest = probeGuestTurnipSource(ctx, inst);
        boolean builtIn = (guest == TurnipLogic.GuestTurnipSource.FLAKE_TURNIP)
            || hasBuiltInGuestTurnip(ctx, inst.rootfsDir());
        return TurnipLogic.classifyInstanceGpu(probeHostGpuState(ctx), guest, builtIn, inst.effectiveZink(ctx));
    }

    static TurnipLogic.GpuState classifyGlobalGpu(Context ctx, List<Instance> instances) {
        boolean hasGlobalCustom = !Distro.getVkIcd(ctx).isEmpty();
        boolean anyReady = false;
        if (instances != null) {
            for (Instance inst : instances) {
                if (probeGuestTurnipSource(ctx, inst) != TurnipLogic.GuestTurnipSource.NONE
                        || hasBuiltInGuestTurnip(ctx, inst.rootfsDir())) {
                    anyReady = true;
                    break;
                }
            }
        }
        return TurnipLogic.classifyGlobalGpu(probeHostGpuState(ctx), hasGlobalCustom, anyReady, Distro.isZinkEnabled(ctx));
    }
}
