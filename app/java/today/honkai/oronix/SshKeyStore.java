package today.honkai.oronix;

import android.content.Context;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import android.util.Log;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Host-side SSH key vault (0700 dir, 0600 files via Os.open) and safe guest ~/.ssh/ sync. */
final class SshKeyStore {
    private static final String TAG = "Oronix.SshKeyStore";
    private static final int MAX_KEY_BYTES = 256 * 1024;
    private static final int MAX_CONFIG_BYTES = 512 * 1024;
    private static final int MAX_META_BYTES = 2 * 1024 * 1024;

    private static final Object LOCK = new Object();
    private static List<SshKeyMeta> cache;

    static final class SshKeyMeta {
        final String id;
        final String name;
        final String algorithm;
        final String comment;
        final String fingerprint;
        final boolean encrypted;
        final String hostPattern;
        final long createdAtMs;
        final String publicKey;

        SshKeyMeta(String id, String name, String algorithm, String comment, String fingerprint,
                   boolean encrypted, String hostPattern, long createdAtMs, String publicKey) {
            this.id = id;
            this.name = name;
            this.algorithm = algorithm;
            this.comment = comment;
            this.fingerprint = fingerprint;
            this.encrypted = encrypted;
            this.hostPattern = hostPattern;
            this.createdAtMs = createdAtMs;
            this.publicKey = publicKey;
        }

        JSONObject toJson() throws JSONException {
            JSONObject o = new JSONObject();
            o.put("id", id);
            o.put("name", name);
            o.put("algorithm", algorithm);
            o.put("comment", comment);
            o.put("fingerprint", fingerprint);
            o.put("encrypted", encrypted);
            o.put("hostPattern", hostPattern);
            o.put("createdAtMs", createdAtMs);
            o.put("publicKey", publicKey);
            return o;
        }

        static SshKeyMeta fromJson(JSONObject o) {
            String rawId = o.optString("id", "").trim();
            if (rawId.isEmpty()) return null;
            String id = SshKeyLogic.sanitizeKeyId(rawId);
            String name = o.optString("name", id).trim();
            if (name.isEmpty()) name = id;
            String alg = o.optString("algorithm", "").trim();
            String comment = SshKeyLogic.sanitizeComment(o.optString("comment", ""));
            String fp = o.optString("fingerprint", "").trim();
            boolean enc = o.optBoolean("encrypted", false);
            String host = SshKeyLogic.sanitizeHostPattern(o.optString("hostPattern", "*"));
            long created = o.optLong("createdAtMs", 0L);
            String pub = o.optString("publicKey", "").trim();
            return new SshKeyMeta(id, name, alg, comment, fp, enc, host, created, pub);
        }
    }

    private SshKeyStore() {}

    static File keysDir(Context ctx) {
        return new File(ctx.getApplicationContext().getFilesDir(), "ssh_keys");
    }

    private static File metaFile(Context ctx) {
        return new File(keysDir(ctx), "keys.json");
    }

    private static File keyFile(Context ctx, String id) {
        return new File(keysDir(ctx), SshKeyLogic.sanitizeKeyId(id) + ".key");
    }

    private static File ensureKeysDir(Context ctx) throws IOException {
        File dir = keysDir(ctx);
        if (!dir.exists()) {
            try {
                Os.mkdir(dir.getPath(), 0700);
            } catch (ErrnoException e) {
                if (e.errno != OsConstants.EEXIST) {
                    if (!dir.mkdirs()) throw new IOException(I18n.t(S.sshstore_err_mkdir, e.getMessage()), e);
                }
            }
        }
        try {
            Os.chmod(dir.getPath(), 0700);
        } catch (ErrnoException e) {
            throw new IOException(I18n.t(S.sshstore_err_chmod_dir, e.getMessage()), e);
        }
        return dir;
    }

    static List<SshKeyMeta> list(Context ctx) {
        synchronized (LOCK) {
            ensureLoadedLocked(ctx.getApplicationContext());
            return new ArrayList<>(cache);
        }
    }

    static SshKeyMeta find(Context ctx, String id) {
        if (id == null || id.trim().isEmpty()) return null;
        synchronized (LOCK) {
            ensureLoadedLocked(ctx.getApplicationContext());
            for (SshKeyMeta m : cache) {
                if (id.equals(m.id)) return m;
            }
            return null;
        }
    }

    static SshKeyMeta createGenerated(Context ctx, String name, String algorithm,
                                      String comment, String hostPattern) throws IOException {
        Context app = ctx.getApplicationContext();
        String cmt = (comment != null && !comment.trim().isEmpty()) ? comment.trim() : "oronix";
        SshKeyLogic.KeyMaterial km;
        String defaultName;
        if (SshKeyLogic.ALG_RSA_4096.equals(algorithm)) {
            km = SshKeyLogic.generateRsa(4096, cmt);
            defaultName = I18n.t(S.sshstore_default_rsa_4096);
        } else if (SshKeyLogic.ALG_RSA_2048.equals(algorithm) || SshKeyLogic.ALG_RSA.equals(algorithm)) {
            km = SshKeyLogic.generateRsa(2048, cmt);
            defaultName = I18n.t(S.sshstore_default_rsa_2048);
        } else {
            km = SshKeyLogic.generateEd25519(cmt);
            defaultName = I18n.t(S.sshstore_default_ed25519);
        }
        String finalName = (name != null && !name.trim().isEmpty()) ? name.trim() : defaultName;
        return storeKeyMaterial(app, finalName, km, hostPattern);
    }

    static SshKeyMeta importPrivateKey(Context ctx, String name, String pemText,
                                       String optionalPubText, String hostPattern) throws IOException {
        Context app = ctx.getApplicationContext();
        SshKeyLogic.KeyMaterial km = SshKeyLogic.parsePrivateKey(pemText, optionalPubText);
        String finalName = (name != null && !name.trim().isEmpty())
            ? name.trim()
            : (!km.comment.isEmpty() ? km.comment : I18n.t(S.sshstore_default_alg_key, SshKeyLogic.algorithmBadge(km.algorithm)));
        return storeKeyMaterial(app, finalName, km, hostPattern);
    }

    private static SshKeyMeta storeKeyMaterial(Context app, String name,
                                               SshKeyLogic.KeyMaterial km, String hostPattern) throws IOException {
        String safeHost = SshKeyLogic.sanitizeHostPattern(hostPattern);
        byte[] keyBytes = km.privateKeyPem.getBytes(StandardCharsets.UTF_8);
        try {
            synchronized (LOCK) {
                ensureLoadedLocked(app);
                ensureKeysDir(app);
                String id = uniqueIdLocked(name);
                File kf = keyFile(app, id);
                writeBytesAtomic(kf, keyBytes, 0600, true);
                SshKeyMeta meta = new SshKeyMeta(id, name, km.algorithm, km.comment,
                    km.fingerprint, km.encrypted, safeHost, System.currentTimeMillis(), km.publicKey);
                cache.add(meta);
                try {
                    saveMetaLocked(app);
                } catch (IOException e) {
                    cache.remove(meta);
                    wipeAndDelete(kf);
                    throw e;
                }
                return meta;
            }
        } finally {
            Arrays.fill(keyBytes, (byte) 0);
        }
    }

    static SshKeyMeta updateMeta(Context ctx, String id, String name, String hostPattern) throws IOException {
        Context app = ctx.getApplicationContext();
        SshKeyMeta updated = null;
        boolean hostChanged = false;
        synchronized (LOCK) {
            ensureLoadedLocked(app);
            for (int i = 0; i < cache.size(); i++) {
                SshKeyMeta cur = cache.get(i);
                if (!cur.id.equals(id)) continue;
                String newName = (name != null && !name.trim().isEmpty()) ? name.trim() : cur.name;
                String newHost = SshKeyLogic.sanitizeHostPattern(hostPattern);
                hostChanged = !newHost.equals(cur.hostPattern);
                updated = new SshKeyMeta(cur.id, newName, cur.algorithm, cur.comment,
                    cur.fingerprint, cur.encrypted, newHost, cur.createdAtMs, cur.publicKey);
                cache.set(i, updated);
                saveMetaLocked(app);
                break;
            }
        }
        if (updated != null && hostChanged) {
            for (Instance inst : InstanceStore.list(app)) {
                if (inst.sshKeyIds.contains(id)) {
                    try {
                        syncInstanceSshKeys(app, inst);
                    } catch (IOException e) {
                        Log.w(TAG, "Failed to refresh ~/.ssh/config for " + inst.id + ": " + e.getMessage());
                    }
                }
            }
        }
        return updated;
    }

    static boolean delete(Context ctx, String id) throws IOException {
        Context app = ctx.getApplicationContext();
        if (id == null || id.trim().isEmpty()) return false;
        boolean removed = false;
        synchronized (LOCK) {
            ensureLoadedLocked(app);
            for (int i = 0; i < cache.size(); i++) {
                if (cache.get(i).id.equals(id)) {
                    cache.remove(i);
                    removed = true;
                    break;
                }
            }
            if (removed) {
                saveMetaLocked(app);
                wipeAndDelete(keyFile(app, id));
            }
        }
        if (removed) {
            List<Instance> affected = new ArrayList<>();
            boolean storeDirty = false;
            for (Instance inst : InstanceStore.list(app)) {
                if (inst.sshKeyIds.remove(id)) {
                    storeDirty = true;
                    affected.add(inst);
                }
            }
            if (storeDirty) InstanceStore.save(app);
            for (Instance inst : affected) {
                try {
                    syncInstanceSshKeys(app, inst);
                } catch (IOException e) {
                    Log.w(TAG, "Failed to remove deleted key from " + inst.id + ": " + e.getMessage());
                }
            }
        }
        return removed;
    }

    static int countInstancesUsingKey(Context ctx, String keyId) {
        if (keyId == null || keyId.isEmpty()) return 0;
        int n = 0;
        for (Instance inst : InstanceStore.list(ctx.getApplicationContext())) {
            if (inst.sshKeyIds.contains(keyId)) n++;
        }
        return n;
    }

    /**
     * Synchronizes an instance's selected SSH keys into {@code <rootfs><effectiveHome>/.ssh/}:
     * writes only {@code oronix_<safeId>} (0600) / {@code .pub} (0644), removes stale {@code oronix_*}
     * files, and updates the managed block in {@code ~/.ssh/config} (0600) without touching user files.
     */
    static void syncInstanceSshKeys(Context ctx, Instance inst) throws IOException {
        if (ctx == null || inst == null) return;
        Context app = ctx.getApplicationContext();
        File rootfs = inst.rootfsDir();
        if (!rootfs.isDirectory()) return;

        String canonRoot = rootfs.getCanonicalPath();
        String effHome = inst.effectiveHome();
        if (effHome == null || !effHome.startsWith("/") || effHome.contains("..")) {
            throw new IOException(I18n.t(S.sshstore_err_home_invalid_arg, effHome));
        }

        String[] homeSegments = effHome.substring(1).split("/");
        if (homeSegments.length == 0) throw new IOException(I18n.t(S.sshstore_err_home_invalid));
        for (String seg : homeSegments) {
            if (seg.isEmpty() || ".".equals(seg) || "..".equals(seg)) {
                throw new IOException(I18n.t(S.sshstore_err_home_unsafe, effHome));
            }
        }

        /* Collect selected keys that still exist in host vault. */
        List<SshKeyMeta> selected = new ArrayList<>();
        Set<String> seenIds = new LinkedHashSet<>();
        for (String kid : inst.sshKeyIds) {
            if (kid == null || kid.isEmpty() || !seenIds.add(kid)) continue;
            SshKeyMeta meta = find(app, kid);
            if (meta != null && keyFile(app, meta.id).isFile()) {
                selected.add(meta);
            }
        }

        /* Inspect existing path components without creating anything yet. */
        File homeDir = rootfs;
        boolean homeExists = true;
        for (String seg : homeSegments) {
            homeDir = new File(homeDir, seg);
            StructStat st = lstatOrNull(homeDir);
            if (st == null) {
                homeExists = false;
            } else {
                if (OsConstants.S_ISLNK(st.st_mode) || !OsConstants.S_ISDIR(st.st_mode)) {
                    throw new IOException(I18n.t(S.sshstore_err_home_symlink, homeDir.getName()));
                }
                if (!isInsideRoot(homeDir.getCanonicalPath(), canonRoot)) {
                    throw new IOException(I18n.t(S.sshstore_err_home_escape));
                }
            }
        }

        File sshDir = new File(homeDir, ".ssh");
        StructStat sshStat = homeExists ? lstatOrNull(sshDir) : null;
        if (sshStat != null) {
            if (OsConstants.S_ISLNK(sshStat.st_mode) || !OsConstants.S_ISDIR(sshStat.st_mode)) {
                throw new IOException(I18n.t(S.sshstore_err_ssh_dir_symlink));
            }
            if (!isInsideRoot(sshDir.getCanonicalPath(), canonRoot)) {
                throw new IOException(I18n.t(S.sshstore_err_ssh_dir_escape));
            }
        }

        /* Avoid touching ~/.ssh when no keys are selected and nothing Oronix-managed exists. */
        if (selected.isEmpty()) {
            if (sshStat == null) return;
            boolean hasManaged = hasAnyManagedFiles(sshDir);
            File cfg = new File(sshDir, "config");
            StructStat cfgSt = lstatOrNull(cfg);
            String existingCfg = (cfgSt != null && OsConstants.S_ISREG(cfgSt.st_mode))
                ? new String(readBytes(cfg, MAX_CONFIG_BYTES), StandardCharsets.UTF_8) : "";
            if (!hasManaged && !SshKeyLogic.hasManagedSshConfigBlock(existingCfg)) {
                return;
            }
        }

        /* Ensure home directory segments and ~/.ssh (0700) exist safely inside rootfs. */
        File cur = rootfs;
        for (String seg : homeSegments) {
            cur = new File(cur, seg);
            ensureSafeDir(cur, canonRoot, 0755);
        }
        ensureSafeDir(sshDir, canonRoot, 0700);
        try {
            Os.chmod(sshDir.getPath(), 0700);
        } catch (ErrnoException e) {
            throw new IOException(I18n.t(S.sshstore_err_chmod_ssh, e.getMessage()), e);
        }

        Set<String> expectedFiles = new HashSet<>();
        List<SshKeyLogic.ManagedEntry> managedEntries = new ArrayList<>();

        for (SshKeyMeta meta : selected) {
            String fname = SshKeyLogic.sanitizeKeyFilename(meta.id);
            File dstKey = ensureSafeRegularTarget(sshDir, fname, canonRoot);
            byte[] keyBytes = readBytes(keyFile(app, meta.id), MAX_KEY_BYTES);
            writeBytesAtomic(dstKey, keyBytes, 0600, true);
            expectedFiles.add(fname);

            if (meta.publicKey != null && !meta.publicKey.isEmpty()) {
                String pubName = fname + ".pub";
                File dstPub = ensureSafeRegularTarget(sshDir, pubName, canonRoot);
                byte[] pubBytes = (meta.publicKey + "\n").getBytes(StandardCharsets.UTF_8);
                writeBytesAtomic(dstPub, pubBytes, 0644, false);
                expectedFiles.add(pubName);
            }
            managedEntries.add(new SshKeyLogic.ManagedEntry(meta.id, meta.hostPattern));
        }

        /* Remove stale oronix_* files without ever touching user's own keys or known_hosts. */
        File[] children = sshDir.listFiles();
        if (children != null) {
            for (File child : children) {
                String nm = child.getName();
                if (!nm.startsWith("oronix_") || expectedFiles.contains(nm)) continue;
                StructStat st = lstatOrNull(child);
                if (st != null && !OsConstants.S_ISDIR(st.st_mode)) {
                    try {
                        Os.remove(child.getPath());
                    } catch (ErrnoException ignored) {}
                }
            }
        }

        /* Atomically merge ~/.ssh/config managed block (0600). */
        File cfgFile = ensureSafeRegularTarget(sshDir, "config", canonRoot);
        String existingCfg = cfgFile.exists()
            ? new String(readBytes(cfgFile, MAX_CONFIG_BYTES), StandardCharsets.UTF_8) : "";
        String mergedCfg = SshKeyLogic.mergeManagedSshConfig(existingCfg, managedEntries);
        if (mergedCfg.isEmpty()) {
            if (cfgFile.exists() && !mergedCfg.equals(existingCfg)) {
                try {
                    Os.remove(cfgFile.getPath());
                } catch (ErrnoException e) {
                    throw new IOException(I18n.t(S.sshstore_err_clean_config, e.getMessage()), e);
                }
            }
        } else if (!mergedCfg.equals(existingCfg)) {
            writeBytesAtomic(cfgFile, mergedCfg.getBytes(StandardCharsets.UTF_8), 0600, false);
        }
    }

    /** Removes Oronix-managed keys & config block from a specific guest home path (e.g. after switching user/fake-root). */
    static void cleanupManagedKeysInHome(File rootfs, String homePath) throws IOException {
        if (rootfs == null || !rootfs.isDirectory() || homePath == null
                || !homePath.startsWith("/") || homePath.contains("..")) return;
        String canonRoot = rootfs.getCanonicalPath();
        String[] homeSegments = homePath.substring(1).split("/");
        if (homeSegments.length == 0) return;
        for (String seg : homeSegments) {
            if (seg.isEmpty() || ".".equals(seg) || "..".equals(seg)) return;
        }

        File homeDir = rootfs;
        for (String seg : homeSegments) {
            homeDir = new File(homeDir, seg);
            StructStat st = lstatOrNull(homeDir);
            if (st == null) return;
            if (OsConstants.S_ISLNK(st.st_mode) || !OsConstants.S_ISDIR(st.st_mode)) return;
            if (!isInsideRoot(homeDir.getCanonicalPath(), canonRoot)) return;
        }
        File sshDir = new File(homeDir, ".ssh");
        StructStat sshStat = lstatOrNull(sshDir);
        if (sshStat == null || OsConstants.S_ISLNK(sshStat.st_mode) || !OsConstants.S_ISDIR(sshStat.st_mode)) return;
        if (!isInsideRoot(sshDir.getCanonicalPath(), canonRoot)) return;

        File[] children = sshDir.listFiles();
        if (children != null) {
            for (File child : children) {
                if (!child.getName().startsWith("oronix_")) continue;
                StructStat st = lstatOrNull(child);
                if (st != null && !OsConstants.S_ISDIR(st.st_mode)) {
                    wipeAndDelete(child);
                }
            }
        }
        File cfgFile = new File(sshDir, "config");
        StructStat cfgSt = lstatOrNull(cfgFile);
        if (cfgSt != null && OsConstants.S_ISREG(cfgSt.st_mode)
                && cfgFile.getCanonicalPath().startsWith(canonRoot + "/")) {
            String existingCfg = new String(readBytes(cfgFile, MAX_CONFIG_BYTES), StandardCharsets.UTF_8);
            if (SshKeyLogic.hasManagedSshConfigBlock(existingCfg)) {
                String mergedCfg = SshKeyLogic.mergeManagedSshConfig(existingCfg, Collections.emptyList());
                if (mergedCfg.isEmpty()) {
                    try { Os.remove(cfgFile.getPath()); } catch (ErrnoException ignored) {}
                } else if (!mergedCfg.equals(existingCfg)) {
                    writeBytesAtomic(cfgFile, mergedCfg.getBytes(StandardCharsets.UTF_8), 0600, false);
                }
            }
        }
    }

    private static boolean hasAnyManagedFiles(File sshDir) {
        File[] children = sshDir.listFiles();
        if (children == null) return false;
        for (File f : children) {
            if (f.getName().startsWith("oronix_")) return true;
        }
        return false;
    }

    /* ======================== Internal Storage & POSIX Helpers ======================== */

    private static void ensureLoadedLocked(Context app) {
        if (cache != null) return;
        List<SshKeyMeta> loaded = new ArrayList<>();
        File mf = metaFile(app);
        if (mf.isFile()) {
            try {
                String txt = new String(readBytes(mf, MAX_META_BYTES), StandardCharsets.UTF_8);
                JSONArray arr = new JSONArray(txt);
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.optJSONObject(i);
                    if (o == null) continue;
                    SshKeyMeta m = SshKeyMeta.fromJson(o);
                    if (m != null && keyFile(app, m.id).isFile()) {
                        loaded.add(m);
                    }
                }
            } catch (Throwable t) {
                Log.w(TAG, "Failed to load ssh keys metadata: " + t);
            }
        }
        cache = loaded;
    }

    private static void saveMetaLocked(Context app) throws IOException {
        ensureKeysDir(app);
        JSONArray arr = new JSONArray();
        byte[] data;
        try {
            for (SshKeyMeta m : cache) arr.put(m.toJson());
            data = arr.toString(2).getBytes(StandardCharsets.UTF_8);
        } catch (JSONException e) {
            throw new IOException(I18n.t(S.sshstore_err_serialize), e);
        }
        writeBytesAtomic(metaFile(app), data, 0600, false);
    }

    private static String uniqueIdLocked(String desired) {
        String base = SshKeyLogic.sanitizeKeyId(desired);
        Set<String> used = new HashSet<>();
        for (SshKeyMeta m : cache) used.add(m.id);
        if (!used.contains(base)) return base;
        for (int n = 2; n < 1000; n++) {
            String suffix = "_" + n;
            String stem = base.length() + suffix.length() > 32
                ? base.substring(0, 32 - suffix.length()) : base;
            String cand = stem + suffix;
            if (!used.contains(cand)) return cand;
        }
        return base.substring(0, Math.min(20, base.length())) + "_" + (System.currentTimeMillis() % 100000);
    }

    private static boolean isInsideRoot(String canonPath, String canonRoot) {
        return canonPath.equals(canonRoot) || canonPath.startsWith(canonRoot + "/");
    }

    private static StructStat lstatOrNull(File f) throws IOException {
        try {
            return Os.lstat(f.getPath());
        } catch (ErrnoException e) {
            if (e.errno == OsConstants.ENOENT) return null;
            throw new IOException(I18n.t(S.sshstore_err_stat, e.getMessage()), e);
        }
    }

    private static void ensureSafeDir(File dir, String canonRoot, int mode) throws IOException {
        StructStat st = lstatOrNull(dir);
        if (st == null) {
            try {
                Os.mkdir(dir.getPath(), mode);
            } catch (ErrnoException e) {
                if (e.errno != OsConstants.EEXIST) {
                    throw new IOException(I18n.t(S.sshstore_err_mkdir_named, dir.getName(), e.getMessage()), e);
                }
            }
            st = lstatOrNull(dir);
        }
        if (st == null || OsConstants.S_ISLNK(st.st_mode) || !OsConstants.S_ISDIR(st.st_mode)) {
            throw new IOException(I18n.t(S.sshstore_err_not_dir, dir.getName()));
        }
        if (!isInsideRoot(dir.getCanonicalPath(), canonRoot)) {
            throw new IOException(I18n.t(S.sshstore_err_dir_escape, dir.getName()));
        }
    }

    private static File ensureSafeRegularTarget(File sshDir, String name, String canonRoot) throws IOException {
        if (name == null || name.isEmpty() || name.contains("/") || ".".equals(name) || "..".equals(name)) {
            throw new IOException(I18n.t(S.sshstore_err_bad_filename, name));
        }
        File target = new File(sshDir, name);
        StructStat st = lstatOrNull(target);
        if (st != null && (OsConstants.S_ISLNK(st.st_mode) || OsConstants.S_ISDIR(st.st_mode)
                || !OsConstants.S_ISREG(st.st_mode))) {
            throw new IOException(I18n.t(S.sshstore_err_not_regular, name));
        }
        if (!target.getCanonicalPath().startsWith(canonRoot + "/")) {
            throw new IOException(I18n.t(S.sshstore_err_file_escape, name));
        }
        return target;
    }

    private static byte[] readBytes(File f, int maxBytes) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        try (FileInputStream in = new FileInputStream(f)) {
            int n;
            while ((n = in.read(buf)) > 0) {
                if (bos.size() + n > maxBytes) throw new IOException(I18n.t(S.sshstore_err_file_too_large, f.getName()));
                bos.write(buf, 0, n);
            }
        } finally {
            Arrays.fill(buf, (byte) 0);
        }
        return bos.toByteArray();
    }

    private static void writeBytesAtomic(File target, byte[] data, int mode, boolean wipeData) throws IOException {
        File parent = target.getParentFile();
        if (parent == null) throw new IOException(I18n.t(S.sshstore_err_invalid_parent));
        File tmp = new File(parent, "." + target.getName() + "." + System.nanoTime()
            + "." + Thread.currentThread().getId() + ".tmp");
        FileDescriptor fd = null;
        try {
            fd = Os.open(tmp.getPath(),
                OsConstants.O_WRONLY | OsConstants.O_CREAT | OsConstants.O_EXCL | OsConstants.O_NOFOLLOW, mode);
            Os.fchmod(fd, mode);
            int off = 0;
            while (off < data.length) {
                int written = Os.write(fd, data, off, data.length - off);
                if (written <= 0) throw new IOException(I18n.t(S.sshstore_err_write_file, target.getName()));
                off += written;
            }
            Os.fsync(fd);
            Os.close(fd);
            fd = null;
            Os.rename(tmp.getPath(), target.getPath());
        } catch (ErrnoException | InterruptedIOException e) {
            throw new IOException(I18n.t(S.sshstore_err_safe_write, e.getMessage()), e);
        } finally {
            if (fd != null) {
                try { Os.close(fd); } catch (Throwable ignored) {}
            }
            if (tmp.exists()) {
                try { Os.remove(tmp.getPath()); } catch (Throwable ignored) {}
            }
            if (wipeData && data != null) {
                Arrays.fill(data, (byte) 0);
            }
        }
    }

    private static void wipeAndDelete(File f) {
        if (f == null) return;
        FileDescriptor fd = null;
        try {
            StructStat st = Os.lstat(f.getPath());
            if (OsConstants.S_ISREG(st.st_mode) && st.st_size > 0 && st.st_size <= MAX_KEY_BYTES) {
                fd = Os.open(f.getPath(), OsConstants.O_WRONLY, 0600);
                byte[] zeros = new byte[(int) st.st_size];
                int off = 0;
                while (off < zeros.length) {
                    int w = Os.write(fd, zeros, off, zeros.length - off);
                    if (w <= 0) break;
                    off += w;
                }
                Os.fsync(fd);
                Os.close(fd);
                fd = null;
            }
        } catch (Throwable ignored) {
        } finally {
            if (fd != null) {
                try { Os.close(fd); } catch (Throwable ignored) {}
            }
            try { Os.remove(f.getPath()); } catch (Throwable ignored) {}
        }
    }
}
