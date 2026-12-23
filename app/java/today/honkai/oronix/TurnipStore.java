package today.honkai.oronix;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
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
 * Turnip driver storage, metadata, ZIP/ELF import validation, host load circuit breaker,
 * and guest Turnip sync/GPU state probing extracted from {@link Distro}.
 */
final class TurnipStore {
    private static final String HOST_TURNIP_ACTIVE_FILE = "active-host-turnip.txt";
    /* Lock invariant: HOST_TURNIP_LOCK lives on TurnipStore and is NEVER nested inside Distro.NIX_LOCK. */
    private static final Object HOST_TURNIP_LOCK = new Object();
    static final String TURNIP_APPLIED_MARKER = ".applied-turnip-sha256";

    private TurnipStore() {}

    static File sharedTurnipFile(Context ctx) {
        return new File(new File(ctx.getApplicationContext().getFilesDir(), "turnip"), "libvulkan_freedreno.so");
    }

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
                return legacy;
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
            try {
                Os.rename(tmp.getPath(), target.getPath());
            } catch (ErrnoException e) {
                throw new IOException(e.getMessage(), e);
            }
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
            try {
                Os.rename(stage.getPath(), dst.getPath());
            } catch (ErrnoException e) {
                throw new IOException(I18n.t(S.distro_err_write_driver, e.getMessage()), e);
            }
            writeActiveHostTurnipName(dir, hashedName);
            File[] files = dir.listFiles();
            if (files != null) {
                for (File f : files) {
                    if (f == null) continue;
                    String fn = f.getName();
                    if (!fn.equals(hashedName) && fn.startsWith("libvulkan_freedreno") && fn.endsWith(".so")) {
                        f.delete();
                    }
                }
            }
            return dst;
        }
    }

    static File instanceTurnipFile(Instance inst) {
        return new File(inst.rootfsDir(), "opt/turnip/libvulkan_freedreno.so");
    }

    static String turnipSlot(boolean host, Instance instOrNull) {
        if (host) return "host";
        return instOrNull != null ? ("guest_" + Distro.safeNixId(instOrNull.id)) : "guest_shared";
    }

    static Distro.TurnipMeta getTurnipMeta(Context ctx, File f, String slot) {
        if (f == null || !f.isFile() || Distro.isSymlink(f)) return null;
        return getTurnipMetaForSha(ctx, Distro.fileSha256(f), slot);
    }

    private static Distro.TurnipMeta getTurnipMetaForSha(Context ctx, String fileSha, String slot) {
        if (fileSha == null || fileSha.isEmpty()) return null;
        String raw = Distro.prefs(ctx).getString(Distro.KEY_TURNIP_META_PREFIX + slot, "");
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

    private static String encodeTurnipMetaJson(Distro.TurnipMeta meta) {
        if (meta == null || meta.sha.isEmpty()) return "";
        try {
            return new JSONObject()
                .put("repo", meta.repo).put("tag", meta.tag).put("asset", meta.asset)
                .put("variant", meta.variant).put("label", meta.label).put("sha", meta.sha)
                .toString();
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static void saveTurnipMeta(Context ctx, String slot, Distro.TurnipMeta meta) {
        String json = encodeTurnipMetaJson(meta);
        if (json.isEmpty()) return;
        Distro.prefs(ctx).edit().putString(Distro.KEY_TURNIP_META_PREFIX + slot, json).apply();
    }

    private static void clearTurnipMeta(Context ctx, String slot) {
        Distro.prefs(ctx).edit().remove(Distro.KEY_TURNIP_META_PREFIX + slot).apply();
    }

    static String turnipSummary(File f) {
        if (f == null || !f.isFile() || Distro.isSymlink(f)) return "";
        String sha = Distro.fileSha256(f);
        return InstanceStore.formatBytes(f.length())
            + (sha.length() >= 8 ? (" · SHA-256 " + sha.substring(0, 8)) : "");
    }

    static String turnipSummaryWithMeta(Context ctx, File f, String slot) {
        if (f == null || !f.isFile() || Distro.isSymlink(f)) return "";
        String sha = Distro.fileSha256(f);
        String base = InstanceStore.formatBytes(f.length())
            + (sha.length() >= 8 ? (" · SHA-256 " + sha.substring(0, 8)) : "");
        Distro.TurnipMeta meta = getTurnipMetaForSha(ctx, sha, slot);
        String name = meta != null ? meta.displayName() : "";
        return name.isEmpty() ? base : (name + " · " + base);
    }

    private static void importTurnipFile(InputStream in, File dst, boolean host) throws IOException {
        if (in == null) throw new IOException(I18n.t(S.distro_err_open_file));
        File parent = dst.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
            throw new IOException(I18n.t(S.distro_err_create_dir, parent.getPath()));
        }
        File tmp = new File(parent, dst.getName() + "." + Distro.TMP_SEQ.incrementAndGet() + ".tmp");
        byte[] head = new byte[MirrorLogic.TURNIP_PROBE_BYTES];
        int headLen = 0;
        long total = 0;
        boolean committed = false;
        try {
            try (OutputStream out = new BufferedOutputStream(new FileOutputStream(tmp), 65536)) {
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) > 0) {
                    total += n;
                    if (total > MirrorLogic.TURNIP_MAX_BYTES) {
                        throw new IOException(I18n.t(S.distro_err_turnip_too_large));
                    }
                    if (headLen < head.length) {
                        int take = Math.min(n, head.length - headLen);
                        System.arraycopy(buf, 0, head, headLen, take);
                        headLen += take;
                    }
                    out.write(buf, 0, n);
                }
            }
            if (total == 0) throw new IOException(I18n.t(S.distro_err_file_empty));
            String err = host
                ? MirrorLogic.validateHostTurnipElf(head, headLen)
                : MirrorLogic.validateGuestTurnipElf(head, headLen);
            if (err != null) throw new IOException(err);
            if (host) {
                try { Os.chmod(tmp.getPath(), 0444); } catch (Throwable ignored) {}
            }
            try {
                Os.rename(tmp.getPath(), dst.getPath());
            } catch (ErrnoException e) {
                throw new IOException(I18n.t(S.distro_err_write_driver, e.getMessage()), e);
            }
            committed = true;
        } finally {
            if (!committed) tmp.delete();
        }
    }

    private static String readZipEntryTextCapped(ZipFile zf, ZipEntry entry, int maxBytes) throws IOException {
        try (InputStream in = zf.getInputStream(entry)) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream(Math.min(maxBytes, 1024));
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) {
                if (bos.size() + n > maxBytes) return "";
                bos.write(buf, 0, n);
            }
            return bos.toString(StandardCharsets.UTF_8.name());
        }
    }

    private static String importTurnipZipFile(File zipFile, File dst, boolean host) throws IOException {
        try (ZipFile zf = new ZipFile(zipFile)) {
            List<String> names = new ArrayList<>();
            ZipEntry metaEntry = null;
            Enumeration<? extends ZipEntry> en = zf.entries();
            while (en.hasMoreElements()) {
                ZipEntry e = en.nextElement();
                String name = e.getName();
                names.add(name);
                if (!e.isDirectory() && metaEntry == null && "meta.json".equalsIgnoreCase(MirrorLogic.baseName(name.replace('\\', '/')))) {
                    metaEntry = e;
                }
            }
            String metaLib = "";
            String metaName = "";
            if (metaEntry != null) {
                try {
                    String txt = readZipEntryTextCapped(zf, metaEntry, 64 * 1024);
                    if (!txt.isEmpty()) {
                        JSONObject o = new JSONObject(txt);
                        metaLib = o.optString("libraryName", "").trim();
                        metaName = o.optString("name", "").trim();
                    }
                } catch (Throwable ignored) {}
            }
            String chosen = MirrorLogic.chooseTurnipZipEntry(names, metaLib);
            ZipEntry soEntry = chosen != null ? zf.getEntry(chosen) : null;
            if (soEntry == null || soEntry.isDirectory()) {
                throw new IOException(I18n.t(S.distro_err_zip_no_so));
            }
            try (InputStream in = zf.getInputStream(soEntry)) {
                importTurnipFile(in, dst, host);
            }
            return metaName;
        } catch (ZipException e) {
            throw new IOException(I18n.t(S.distro_err_zip_invalid), e);
        }
    }

    private static File prepareTurnipDest(Context app, boolean host, Instance instOrNull) throws IOException {
        if (host && !"arm64-v8a".equals(Distro.deviceAbi())) {
            throw new IOException(I18n.t(S.distro_err_host_turnip_abi, Distro.deviceAbi()));
        }
        if (!host) Distro.ensureSharedNix(app);
        File dst;
        if (host) {
            dst = new File(hostTurnipDir(app), "libvulkan_freedreno.stage." + Distro.TMP_SEQ.incrementAndGet() + ".tmp");
        } else {
            dst = instOrNull != null ? instanceTurnipFile(instOrNull) : sharedTurnipFile(app);
        }
        File parent = dst.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
            throw new IOException(I18n.t(S.distro_err_create_dir, parent.getPath()));
        }
        return dst;
    }

    private static void finalizeTurnipInstall(Context app, boolean host, Instance instOrNull, File dst, Distro.TurnipMeta meta) {
        String slot = turnipSlot(host, instOrNull);
        String sha = Distro.fileSha256(dst);
        if (meta != null && !sha.isEmpty()) saveTurnipMeta(app, slot, meta.withSha(sha));
        else clearTurnipMeta(app, slot);
        if (host) resetHostTurnipBreaker(app);
        else if (instOrNull != null) Distro.syncRuntimeConfig(app, instOrNull);
        else Distro.syncAllInstalled(app);
    }

    /** Imports either a raw .so or a Turnip .zip archive (auto-detected by magic bytes). */
    static void importTurnipStream(Context ctx, boolean host, Instance instOrNull,
                                   InputStream in, String fallbackLabel) throws IOException {
        if (in == null) throw new IOException(I18n.t(S.distro_err_open_file));
        Context app = ctx.getApplicationContext();
        File dst = prepareTurnipDest(app, host, instOrNull);
        boolean committed = false;
        try {
            PushbackInputStream pb = new PushbackInputStream(in, 4);
            byte[] magic = new byte[4];
            int got = 0;
            while (got < 4) {
                int r = pb.read(magic, got, 4 - got);
                if (r <= 0) break;
                got += r;
            }
            if (got == 0) throw new IOException(I18n.t(S.distro_err_file_empty));
            pb.unread(magic, 0, got);
            String label = fallbackLabel != null ? fallbackLabel.trim() : "";
            if (MirrorLogic.isZipHeader(magic, got)) {
                File tmpZip = new File(dst.getParentFile(), dst.getName() + "." + Distro.TMP_SEQ.incrementAndGet() + ".zip.tmp");
                try {
                    try (OutputStream out = new BufferedOutputStream(new FileOutputStream(tmpZip), 65536)) {
                        byte[] buf = new byte[65536];
                        long total = 0;
                        int n;
                        while ((n = pb.read(buf)) > 0) {
                            total += n;
                            if (total > MirrorLogic.TURNIP_MAX_BYTES) {
                                throw new IOException(I18n.t(S.distro_err_zip_too_large));
                            }
                            out.write(buf, 0, n);
                        }
                    }
                    String metaName = importTurnipZipFile(tmpZip, dst, host);
                    if (!metaName.isEmpty()) label = metaName;
                } finally {
                    tmpZip.delete();
                }
            } else {
                importTurnipFile(pb, dst, host);
            }
            File finalDst = host ? commitHostTurnipStaged(app, dst) : dst;
            committed = true;
            Distro.TurnipMeta meta = label.isEmpty() ? null : new Distro.TurnipMeta("", "", "", "", label, "");
            finalizeTurnipInstall(app, host, instOrNull, finalDst, meta);
        } finally {
            if (host && !committed) dst.delete();
        }
    }

    static void importTurnipZip(Context ctx, boolean host, Instance instOrNull,
                                File zipFile, Distro.TurnipMeta meta) throws IOException {
        Context app = ctx.getApplicationContext();
        File dst = prepareTurnipDest(app, host, instOrNull);
        boolean committed = false;
        try {
            importTurnipZipFile(zipFile, dst, host);
            File finalDst = host ? commitHostTurnipStaged(app, dst) : dst;
            committed = true;
            finalizeTurnipInstall(app, host, instOrNull, finalDst, meta);
        } finally {
            if (host && !committed) dst.delete();
        }
    }

    static final class DualInstallResult {
        final String hostSha;
        final String guestSha;
        final List<Instance> staleInstances;

        DualInstallResult(String hostSha, String guestSha, List<Instance> staleInstances) {
            this.hostSha = hostSha != null ? hostSha : "";
            this.guestSha = guestSha != null ? guestSha : "";
            this.staleInstances = staleInstances != null ? staleInstances : new ArrayList<>();
        }
    }

    static List<Instance> collectStaleGuestTurnipInstances(Context ctx) {
        Context app = ctx.getApplicationContext();
        List<Instance> stale = new ArrayList<>();
        for (Instance inst : InstanceStore.list(app)) {
            if (checkGuestTurnipSyncState(app, inst).isDirty()) {
                stale.add(inst);
            }
        }
        return stale;
    }

    /**
     * Atomically stages, validates, and commits a same-tag (Host + Shared Guest) Turnip pair.
     * Both ELF archives are extracted and verified before any live file or preference is touched;
     * any error during the two-phase rename rolls back both sides cleanly.
     */
    static DualInstallResult commitDualTurnipZips(Context ctx, File hostZip, Distro.TurnipMeta hostMeta,
                                                  File guestZip, Distro.TurnipMeta guestMeta) throws IOException {
        Context app = ctx.getApplicationContext();
        if (!"arm64-v8a".equals(Distro.deviceAbi())) {
            throw new IOException(I18n.t(S.distro_err_host_turnip_abi, Distro.deviceAbi()));
        }
        if (hostZip == null || !hostZip.isFile() || guestZip == null || !guestZip.isFile()) {
            throw new IOException(I18n.t(S.distro_err_open_file));
        }
        Distro.ensureSharedNix(app);

        File hostDir = hostTurnipDir(app);
        if (!hostDir.isDirectory() && !hostDir.mkdirs()) {
            throw new IOException(I18n.t(S.distro_err_create_dir, hostDir.getPath()));
        }
        File guestDst = sharedTurnipFile(app);
        File guestDir = guestDst.getParentFile();
        if (guestDir != null && !guestDir.isDirectory() && !guestDir.mkdirs()) {
            throw new IOException(I18n.t(S.distro_err_create_dir, guestDir.getPath()));
        }

        long seq = Distro.TMP_SEQ.incrementAndGet();
        File hostStage = new File(hostDir, ".dual-host." + seq + ".stage.tmp");
        File guestStage = new File(guestDir, ".dual-guest." + seq + ".stage.tmp");
        File guestBak = new File(guestDir, ".dual-guest." + seq + ".bak");
        String hostSha;
        String guestSha;
        boolean committed = false;

        try {
            /* Phase 1: Stage & validate BOTH before mutating any live file, pref, or flake. */
            importTurnipZipFile(hostZip, hostStage, true);
            hostSha = Distro.fileSha256(hostStage);
            if (hostSha.isEmpty()) {
                throw new IOException(I18n.t(S.distro_err_write_driver, "host sha256 failed"));
            }
            importTurnipZipFile(guestZip, guestStage, false);
            guestSha = Distro.fileSha256(guestStage);
            if (guestSha.isEmpty()) {
                throw new IOException(I18n.t(S.distro_err_write_driver, "guest sha256 failed"));
            }

            /* Phase 2: Two-phase commit under HOST_TURNIP_LOCK (never nested inside Distro.NIX_LOCK). */
            String hostHashedName = TurnipLogic.hostTurnipFileName(hostSha);
            File hostDst = new File(hostDir, hostHashedName);
            File activeFile = new File(hostDir, HOST_TURNIP_ACTIVE_FILE);
            synchronized (HOST_TURNIP_LOCK) {
                String prevHostActive = Distro.readTrimmed(activeFile);
                boolean hostExisted = hostDst.isFile() && !Distro.isSymlink(hostDst)
                    && hostSha.equals(Distro.fileSha256(hostDst));
                boolean movedHostStage = false;
                boolean updatedActive = false;
                boolean backedUpGuest = false;
                boolean movedGuestStage = false;
                try {
                    /* Step 1 (Host): move stage -> hashed dst (or drop stage if identical file exists) & write active pointer. */
                    if (!hostExisted) {
                        try {
                            Os.rename(hostStage.getPath(), hostDst.getPath());
                        } catch (ErrnoException e) {
                            throw new IOException(I18n.t(S.distro_err_write_driver, e.getMessage()), e);
                        }
                        movedHostStage = true;
                    } else {
                        hostStage.delete();
                    }
                    writeActiveHostTurnipName(hostDir, hostHashedName);
                    updatedActive = true;

                    /* Step 2 (Guest): back up existing live file, then atomically install staged guest driver. */
                    if (guestDst.isFile() || Distro.isSymlink(guestDst)) {
                        try {
                            Os.rename(guestDst.getPath(), guestBak.getPath());
                        } catch (ErrnoException e) {
                            throw new IOException(I18n.t(S.distro_err_write_driver, e.getMessage()), e);
                        }
                        backedUpGuest = true;
                    }
                    try {
                        Os.rename(guestStage.getPath(), guestDst.getPath());
                    } catch (ErrnoException e) {
                        throw new IOException(I18n.t(S.distro_err_write_driver, e.getMessage()), e);
                    }
                    movedGuestStage = true;
                    committed = true;
                } catch (Throwable t) {
                    if (backedUpGuest) {
                        try {
                            if (movedGuestStage) guestDst.delete();
                            if (guestBak.exists()) Os.rename(guestBak.getPath(), guestDst.getPath());
                        } catch (Throwable ignored) {}
                    } else if (movedGuestStage) {
                        try { guestDst.delete(); } catch (Throwable ignored) {}
                    }
                    if (updatedActive) {
                        try {
                            if (!prevHostActive.isEmpty()) writeActiveHostTurnipName(hostDir, prevHostActive);
                            else activeFile.delete();
                        } catch (Throwable ignored) {}
                    }
                    if (movedHostStage && !hostExisted && !hostHashedName.equals(prevHostActive)) {
                        try { hostDst.delete(); } catch (Throwable ignored) {}
                    }
                    if (t instanceof IOException) throw (IOException) t;
                    if (t instanceof RuntimeException) throw (RuntimeException) t;
                    if (t instanceof Error) throw (Error) t;
                    throw new IOException(t.getMessage(), t);
                }

                /* Both renames succeeded: delete backup & prune stale host .so files. */
                if (backedUpGuest) guestBak.delete();
                File[] files = hostDir.listFiles();
                if (files != null) {
                    for (File f : files) {
                        if (f == null) continue;
                        String fn = f.getName();
                        if (!fn.equals(hostHashedName) && fn.startsWith("libvulkan_freedreno") && fn.endsWith(".so")) {
                            f.delete();
                        }
                    }
                }
            }
        } finally {
            if (hostStage.exists()) hostStage.delete();
            if (guestStage.exists()) guestStage.delete();
            if (!committed && guestBak.exists() && !guestDst.exists()) {
                try { Os.rename(guestBak.getPath(), guestDst.getPath()); } catch (Throwable ignored) {}
            }
        }

        /* Post-commit finalization (outside HOST_TURNIP_LOCK): single atomic SharedPreferences commit. */
        SharedPreferences.Editor ed = Distro.prefs(app).edit()
            .remove(Distro.KEY_HOST_TURNIP_PENDING)
            .remove(Distro.KEY_HOST_TURNIP_BLOCKED)
            .remove(Distro.KEY_HOST_TURNIP_ERR);
        String hostSlotKey = Distro.KEY_TURNIP_META_PREFIX + turnipSlot(true, null);
        String guestSlotKey = Distro.KEY_TURNIP_META_PREFIX + turnipSlot(false, null);
        String hostJson = encodeTurnipMetaJson(hostMeta != null ? hostMeta.withSha(hostSha) : null);
        String guestJson = encodeTurnipMetaJson(guestMeta != null ? guestMeta.withSha(guestSha) : null);
        if (!hostJson.isEmpty()) ed.putString(hostSlotKey, hostJson);
        else ed.remove(hostSlotKey);
        if (!guestJson.isEmpty()) ed.putString(guestSlotKey, guestJson);
        else ed.remove(guestSlotKey);
        ed.commit();

        WaylandServer.clearCachedGpuFlags();
        Distro.syncAllInstalled(app);
        return new DualInstallResult(hostSha, guestSha, collectStaleGuestTurnipInstances(app));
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
        clearTurnipMeta(app, turnipSlot(true, null));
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
        if (sha.equals(sp.getString(Distro.KEY_HOST_TURNIP_PENDING, ""))) {
            return I18n.t(S.distro_turnip_blocked_crash);
        }
        return "";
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
            sp.edit()
                .remove(Distro.KEY_HOST_TURNIP_PENDING)
                .putString(Distro.KEY_HOST_TURNIP_BLOCKED, sha)
                .putString(Distro.KEY_HOST_TURNIP_ERR, "__CRASH__")
                .commit();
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

    static void removeGuestTurnip(Context ctx, Instance instOrNull) {
        Context app = ctx.getApplicationContext();
        clearTurnipMeta(app, turnipSlot(false, instOrNull));
        if (instOrNull != null) {
            instanceTurnipFile(instOrNull).delete();
            new File(instOrNull.rootfsDir(),
                MirrorLogic.FLAKE_DIR_PATH.substring(1) + "/turnip/libvulkan_freedreno.so").delete();
            Distro.syncRuntimeConfig(app, instOrNull);
        } else {
            File shared = sharedTurnipFile(app);
            File dir = shared.getParentFile();
            if (dir != null) dir.mkdirs();
            shared.delete();
            Distro.syncAllInstalled(app);
        }
    }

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
        String json = "";
        if (icd.length() > 0 && icd.length() <= 8192) {
            json = Distro.readTrimmed(icd);
        }
        return TurnipLogic.isOronixTurnipIcd(false, icd.getPath(), json);
    }

    static TurnipLogic.HostGpuState probeHostGpuState(Context ctx, boolean hasGuestTurnip) {
        File hostFile = hostTurnipFile(ctx);
        boolean hasHost = hostFile.isFile() && !Distro.isSymlink(hostFile) && hostFile.length() > 0;
        if (WaylandServer.isRunning()) {
            if (WaylandServer.isGpuAvailable()) return TurnipLogic.HostGpuState.ACTIVE_DMABUF;
            if (Build.VERSION.SDK_INT < 29) {
                return (hasHost || hasGuestTurnip)
                    ? TurnipLogic.HostGpuState.API_UNSUPPORTED
                    : TurnipLogic.HostGpuState.MISSING;
            }
            if (!hasHost) return TurnipLogic.HostGpuState.MISSING;
            if (!hostTurnipBlockedError(ctx).isEmpty()) return TurnipLogic.HostGpuState.BLOCKED;
            return TurnipLogic.HostGpuState.RUNTIME_FAILED;
        }
        if (Build.VERSION.SDK_INT < 29 && (hasHost || hasGuestTurnip)) {
            return TurnipLogic.HostGpuState.API_UNSUPPORTED;
        }
        if (!hasHost) return TurnipLogic.HostGpuState.MISSING;
        if (!hostTurnipBlockedError(ctx).isEmpty()) return TurnipLogic.HostGpuState.BLOCKED;
        return TurnipLogic.HostGpuState.READY_IDLE;
    }

    static TurnipLogic.GuestTurnipSource probeGuestTurnipSource(Context ctx, Instance inst) {
        if (inst == null) return TurnipLogic.GuestTurnipSource.NONE;
        String custom = (inst.vkIcd != null ? inst.vkIcd : Distro.getVkIcd(ctx)).trim();
        if (!custom.isEmpty()) return TurnipLogic.GuestTurnipSource.CUSTOM_ICD;
        File instFile = instanceTurnipFile(inst);
        if (instFile.isFile() && !Distro.isSymlink(instFile)) return TurnipLogic.GuestTurnipSource.INSTANCE_OVERRIDE;
        File sharedFile = sharedTurnipFile(ctx);
        if (sharedFile.isFile() && !Distro.isSymlink(sharedFile)) return TurnipLogic.GuestTurnipSource.SHARED;
        File rf = inst.rootfsDir();
        if (rf.isDirectory()) {
            Distro.sharedNixDir(ctx);
            File fb = AppCatalog.resolveGuestPath(rf, Distro.FALLBACK_VK_ICD);
            if (fb != null && fb.isFile()) return TurnipLogic.GuestTurnipSource.CUSTOM_ICD;
        }
        return TurnipLogic.GuestTurnipSource.NONE;
    }

    static String desiredGuestTurnipSha(Context ctx, Instance inst) {
        if (inst == null) return "";
        File instFile = instanceTurnipFile(inst);
        if (instFile.isFile() && !Distro.isSymlink(instFile)) return Distro.fileSha256(instFile);
        File sharedFile = sharedTurnipFile(ctx);
        if (sharedFile.isFile() && !Distro.isSymlink(sharedFile)) return Distro.fileSha256(sharedFile);
        return "";
    }

    static TurnipLogic.TurnipSyncState checkGuestTurnipSyncState(Context ctx, Instance inst) {
        if (inst == null) return TurnipLogic.TurnipSyncState.CLEAN;
        if (probeGuestTurnipSource(ctx, inst) == TurnipLogic.GuestTurnipSource.CUSTOM_ICD) {
            return TurnipLogic.TurnipSyncState.CLEAN;
        }
        File rootfs = inst.rootfsDir();
        if (!new File(rootfs, "usr/bin/nix").exists()) return TurnipLogic.TurnipSyncState.CLEAN;
        boolean hasRuntime = Distro.hasRuntimeGcRoot(ctx, inst.id);
        if (!hasRuntime) return TurnipLogic.TurnipSyncState.CLEAN;
        boolean builtIn = hasBuiltInGuestTurnip(ctx, rootfs);
        String desired = desiredGuestTurnipSha(ctx, inst);
        File appliedFile = new File(rootfs, MirrorLogic.FLAKE_DIR_PATH.substring(1) + "/" + TURNIP_APPLIED_MARKER);
        String applied = Distro.readTrimmed(appliedFile);
        return TurnipLogic.classifyGuestTurnipSync(desired, applied, builtIn, hasRuntime);
    }

    static TurnipLogic.GpuState classifyInstanceGpu(Context ctx, Instance inst) {
        if (inst == null) return TurnipLogic.GpuState.SW_SHM;
        TurnipLogic.GuestTurnipSource guest = probeGuestTurnipSource(ctx, inst);
        boolean builtIn = hasBuiltInGuestTurnip(ctx, inst.rootfsDir());
        TurnipLogic.TurnipSyncState sync = (guest == TurnipLogic.GuestTurnipSource.CUSTOM_ICD)
            ? TurnipLogic.TurnipSyncState.CLEAN
            : checkGuestTurnipSyncState(ctx, inst);
        boolean hasAnyGuest = guest != TurnipLogic.GuestTurnipSource.NONE || builtIn;
        TurnipLogic.HostGpuState host = probeHostGpuState(ctx, hasAnyGuest);
        return TurnipLogic.classifyInstanceGpu(host, guest, builtIn, sync.isDirty(), inst.effectiveZink(ctx));
    }

    static TurnipLogic.GpuState classifyGlobalGpu(Context ctx, List<Instance> instances) {
        File shared = sharedTurnipFile(ctx);
        boolean hasShared = shared.isFile() && !Distro.isSymlink(shared);
        boolean hasGlobalCustom = !Distro.getVkIcd(ctx).isEmpty();
        boolean anyReady = false;
        boolean anyDirty = false;
        boolean anyInstGuest = false;
        if (instances != null) {
            for (Instance inst : instances) {
                TurnipLogic.GuestTurnipSource src = probeGuestTurnipSource(ctx, inst);
                boolean builtIn = hasBuiltInGuestTurnip(ctx, inst.rootfsDir());
                if (src == TurnipLogic.GuestTurnipSource.CUSTOM_ICD) {
                    anyReady = true;
                    anyInstGuest = true;
                } else {
                    TurnipLogic.TurnipSyncState sync = checkGuestTurnipSyncState(ctx, inst);
                    if (sync.isDirty()) {
                        anyDirty = true;
                        anyInstGuest = true;
                    } else if (builtIn) {
                        anyReady = true;
                        anyInstGuest = true;
                    } else if (src != TurnipLogic.GuestTurnipSource.NONE) {
                        anyInstGuest = true;
                    }
                }
            }
        }
        TurnipLogic.HostGpuState host = probeHostGpuState(ctx, hasShared || hasGlobalCustom || anyInstGuest);
        return TurnipLogic.classifyGlobalGpu(host, hasShared, hasGlobalCustom, anyReady, anyDirty, Distro.isZinkEnabled(ctx));
    }

    static void writeAppliedTurnipMarker(File rootfs) {
        File flakeDir = new File(rootfs, MirrorLogic.FLAKE_DIR_PATH.substring(1));
        File flakeTurnip = new File(flakeDir, "turnip/libvulkan_freedreno.so");
        String sha = (flakeTurnip.isFile() && !Distro.isSymlink(flakeTurnip)) ? Distro.fileSha256(flakeTurnip) : "";
        String norm = TurnipLogic.normalizeTurnipSha(sha);
        try {
            flakeDir.mkdirs();
            Distro.writeTextIfChanged(new File(flakeDir, TURNIP_APPLIED_MARKER),
                (norm.isEmpty() ? TurnipLogic.TURNIP_SHA_NONE : norm) + "\n");
        } catch (Throwable ignored) {}
    }
}
