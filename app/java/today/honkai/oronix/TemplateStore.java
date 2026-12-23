package today.honkai.oronix;

import android.content.Context;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.PushbackInputStream;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Host-private template storage (<filesDir>/templates/), pure-Java HTTP/archive sync, and guest snapshot export. */
final class TemplateStore {
    private static final Object LOCK = new Object();

    static final class FetchResult {
        final boolean notModified;
        final List<TemplateLogic.TemplateSpec> templates;
        final String resolvedUrl;
        final String etag;
        final String lastModified;

        FetchResult(boolean notModified, List<TemplateLogic.TemplateSpec> templates,
                    String resolvedUrl, String etag, String lastModified) {
            this.notModified = notModified;
            this.templates = templates;
            this.resolvedUrl = resolvedUrl != null ? resolvedUrl : "";
            this.etag = etag != null ? etag : "";
            this.lastModified = lastModified != null ? lastModified : "";
        }

        static FetchResult notModified(String resolvedUrl) {
            return new FetchResult(true, java.util.Collections.emptyList(), resolvedUrl, "", "");
        }
    }

    static final class SyncResult {
        final boolean notModified;
        final TemplateLogic.TemplateSpec template;

        SyncResult(boolean notModified, TemplateLogic.TemplateSpec template) {
            this.notModified = notModified;
            this.template = template;
        }
    }

    static File templatesDir(Context ctx) {
        return new File(ctx.getApplicationContext().getFilesDir(), "templates");
    }

    static List<TemplateLogic.TemplateSpec> listAll(Context ctx) {
        List<TemplateLogic.TemplateSpec> out = new ArrayList<>();
        out.addAll(TemplateLogic.builtinTemplates());
        List<TemplateLogic.TemplateSpec> locals = new ArrayList<>();
        List<TemplateLogic.TemplateSpec> remotes = new ArrayList<>();
        synchronized (LOCK) {
            File dir = templatesDir(ctx);
            File[] files = dir.isDirectory() ? dir.listFiles() : null;
            if (files != null) {
                for (File f : files) {
                    if (f == null || isSymlink(f) || !f.isFile()) continue;
                    String fn = f.getName();
                    if (!fn.endsWith(".json") || fn.startsWith(".")) continue;
                    if (f.length() <= 0 || f.length() > TemplateLogic.MAX_TEMPLATE_JSON_BYTES) continue;
                    String stem = fn.substring(0, fn.length() - 5);
                    if (!stem.equals(TemplateLogic.safeTemplateId(stem)) || TemplateLogic.isBuiltinId(stem)) continue;
                    try {
                        String raw = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
                        TemplateLogic.TemplateSpec spec = TemplateLogic.parseTemplateJson(raw);
                        spec.id = stem;
                        spec.builtin = false;
                        if (spec.isRemote()) remotes.add(spec);
                        else locals.add(spec);
                    } catch (Throwable ignored) {}
                }
            }
        }
        Comparator<TemplateLogic.TemplateSpec> cmp = Comparator
            .comparingLong((TemplateLogic.TemplateSpec s) -> s.updatedAtMs).reversed()
            .thenComparing(s -> s.name != null ? s.name.toLowerCase(Locale.ROOT) : "");
        locals.sort(cmp);
        remotes.sort(cmp);
        out.addAll(locals);
        out.addAll(remotes);
        return out;
    }

    static TemplateLogic.TemplateSpec find(Context ctx, String id) {
        if (id == null || id.isEmpty()) return null;
        TemplateLogic.TemplateSpec builtin = TemplateLogic.findBuiltin(id);
        if (builtin != null) return builtin;
        String safe = TemplateLogic.safeTemplateId(id);
        if (safe.isEmpty() || !safe.equals(id) || TemplateLogic.isBuiltinId(safe)) return null;
        synchronized (LOCK) {
            try {
                File f = safeTemplateFile(ctx, safe);
                if (!f.isFile() || isSymlink(f) || f.length() > TemplateLogic.MAX_TEMPLATE_JSON_BYTES) return null;
                String raw = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
                TemplateLogic.TemplateSpec spec = TemplateLogic.parseTemplateJson(raw);
                spec.id = safe;
                spec.builtin = false;
                return spec;
            } catch (Throwable ignored) {
                return null;
            }
        }
    }

    static String uniqueId(Context ctx, String desired) {
        String base = TemplateLogic.safeTemplateId(desired);
        if (base.isEmpty() || TemplateLogic.isBuiltinId(base)) base = "tpl";
        Set<String> used = new HashSet<>();
        for (TemplateLogic.TemplateSpec b : TemplateLogic.builtinTemplates()) used.add(b.id);
        synchronized (LOCK) {
            File dir = templatesDir(ctx);
            File[] files = dir.isDirectory() ? dir.listFiles() : null;
            if (files != null) {
                for (File f : files) {
                    String fn = f.getName();
                    if (fn.endsWith(".json")) used.add(fn.substring(0, fn.length() - 5));
                }
            }
        }
        if (!used.contains(base)) return base;
        for (int n = 2; n < 10000; n++) {
            String cand = base + "-" + n;
            if (!used.contains(cand)) return cand;
        }
        return base + "-" + (System.currentTimeMillis() % 1000000L);
    }

    static TemplateLogic.TemplateSpec save(Context ctx, TemplateLogic.TemplateSpec spec) throws IOException {
        if (spec == null) throw new IOException(I18n.t(S.tplstore_err_null));
        String id = TemplateLogic.safeTemplateId(spec.id);
        if (id.isEmpty() || TemplateLogic.isBuiltinId(id)) {
            id = uniqueId(ctx, spec.name);
        }
        spec.id = id;
        spec.builtin = false;
        spec.schemaVersion = TemplateLogic.SCHEMA_VERSION;
        if (spec.name == null || spec.name.trim().isEmpty()) spec.name = id;
        if (spec.updatedAtMs <= 0) spec.updatedAtMs = System.currentTimeMillis();

        String json = TemplateLogic.serializeTemplateJson(spec, true);
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > TemplateLogic.MAX_TEMPLATE_JSON_BYTES) {
            throw new IOException(I18n.t(S.tplstore_err_too_large));
        }
        synchronized (LOCK) {
            File dir = templatesDir(ctx);
            if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException(I18n.t(S.tplstore_err_mkdir));
            File target = safeTemplateFile(ctx, id);
            if (isSymlink(target) || target.isDirectory()) throw new IOException(I18n.t(S.tplstore_err_target_bad));
            File tmp = new File(dir, "." + id + ".json.tmp");
            try {
                try (FileOutputStream fos = new FileOutputStream(tmp)) {
                    fos.write(bytes);
                    fos.getFD().sync();
                }
                if (!tmp.renameTo(target)) {
                    try (FileOutputStream fos = new FileOutputStream(target)) {
                        fos.write(bytes);
                    }
                    tmp.delete();
                }
            } finally {
                if (tmp.exists()) tmp.delete();
            }
        }
        return spec;
    }

    static boolean delete(Context ctx, String id) {
        if (id == null || id.isEmpty() || TemplateLogic.isBuiltinId(id)) return false;
        String safe = TemplateLogic.safeTemplateId(id);
        if (safe.isEmpty() || !safe.equals(id)) return false;
        synchronized (LOCK) {
            try {
                File f = safeTemplateFile(ctx, safe);
                return f.isFile() && !isSymlink(f) && f.delete();
            } catch (IOException e) {
                return false;
            }
        }
    }

    static TemplateLogic.TemplateSpec duplicate(Context ctx, TemplateLogic.TemplateSpec src, String newName) throws IOException {
        String name = (newName != null && !newName.trim().isEmpty())
            ? newName.trim() : (src != null ? I18n.t(S.tpl_copy_suffix, src.name) : I18n.t(S.tplstore_new_name));
        String id = uniqueId(ctx, name);
        TemplateLogic.TemplateSpec copy = TemplateLogic.duplicateTemplate(src, id, name, System.currentTimeMillis());
        return save(ctx, copy);
    }

    /* ======================== REMOTE HTTP IMPORT & SYNC ======================== */

    /** Fetches one or more templates over host Java HTTP (0 instances required, respects proxy & GitHub mirror). */
    static FetchResult fetchRemoteTemplates(Context ctx, String rawUrl, String ifNoneMatch,
                                            String ifModifiedSince, Distro.CancelToken cancel) throws IOException {
        TemplateLogic.ResolvedRemote resolved = TemplateLogic.resolveRemoteUrl(rawUrl, "");
        if (resolved == null) {
            throw new IOException(I18n.t(S.tplstore_err_bad_url));
        }
        String rawProxy = Distro.getProxy(ctx);
        Proxy proxy = Distro.parseProxy(rawProxy);
        List<GithubMirrorPolicy.CandidateUrl> candidates = Distro.githubCandidateUrls(ctx, resolved.fetchUrl, rawProxy);
        if (candidates.isEmpty()) {
            throw new IOException(I18n.t(S.tplstore_err_bad_url));
        }
        IOException lastErr = null;
        for (int ci = 0; ci < candidates.size(); ci++) {
            GithubMirrorPolicy.CandidateUrl cand = candidates.get(ci);
            if (cancel != null) cancel.check();
            int connectTimeout = cand.isMirrored() ? GithubMirrorPolicy.MIRROR_CONNECT_TIMEOUT_MS : 15000;
            HttpURLConnection conn = null;
            try {
                conn = Distro.openFollowingRedirects(
                    ctx, cand.url, proxy, MirrorLogic.ACCEPT_ANY, ifNoneMatch, ifModifiedSince, connectTimeout, cancel);
                if (conn.getResponseCode() == 304) {
                    if (cand.isMirrored() && GithubMirrorPolicy.isPublicGithubMirror(cand.mirrorPrefix)) {
                        GithubMirrorPolicy.SHARED_MIRROR_COOLDOWN.recordSuccess(cand.mirrorPrefix);
                    }
                    return FetchResult.notModified(resolved.originalUrl);
                }
                String etag = MirrorLogic.sanitizeHeaderValue(conn.getHeaderField("ETag"));
                String lastMod = MirrorLogic.sanitizeHeaderValue(conn.getHeaderField("Last-Modified"));
                long now = System.currentTimeMillis();

                try (PushbackInputStream pb = new PushbackInputStream(new BufferedInputStream(conn.getInputStream(), 32768), 4)) {
                    byte[] magic = new byte[4];
                    int got = 0;
                    while (got < 4) {
                        if (cancel != null) cancel.check();
                        int r = pb.read(magic, got, 4 - got);
                        if (r <= 0) break;
                        got += r;
                    }
                    if (got == 0) throw new IOException(I18n.t(S.tplstore_err_remote_empty));
                    pb.unread(magic, 0, got);

                    List<TemplateLogic.TemplateSpec> list;
                    if (MirrorLogic.isGzipHeader(magic, got)) {
                        list = TemplateLogic.readTemplatesFromTarGz(pb, resolved.originalUrl, etag, lastMod, now);
                    } else if (MirrorLogic.isZipHeader(magic, got)) {
                        list = TemplateLogic.readTemplatesFromZip(pb, resolved.originalUrl, etag, lastMod, now);
                    } else if (TemplateLogic.REMOTE_KIND_ARCHIVE.equals(resolved.kind)) {
                        throw new IOException(I18n.t(S.tplstore_err_remote_archive));
                    } else {
                        String json = readCappedUtf8(pb, TemplateLogic.MAX_TEMPLATE_JSON_BYTES, cancel);
                        TemplateLogic.TemplateSpec spec = TemplateLogic.parseTemplateJson(json);
                        if (spec.name.isEmpty() || spec.nameWasDefaulted) {
                            spec.name = resolved.suggestedName;
                            spec.nameWasDefaulted = false;
                        }
                        TemplateLogic.attachRemoteMeta(spec, resolved.originalUrl, TemplateLogic.REMOTE_KIND_JSON,
                            etag, lastMod, "", now);
                        list = java.util.Collections.singletonList(spec);
                    }
                    if (cand.isMirrored() && GithubMirrorPolicy.isPublicGithubMirror(cand.mirrorPrefix)) {
                        GithubMirrorPolicy.SHARED_MIRROR_COOLDOWN.recordSuccess(cand.mirrorPrefix);
                    }
                    return new FetchResult(false, list, resolved.originalUrl, etag, lastMod);
                }
            } catch (IOException e) {
                if (cancel != null && cancel.isCancelled()) throw new Distro.CancelledException();
                if (e instanceof Distro.CancelledException) throw e;
                lastErr = e;
                if (cand.isMirrored() && GithubMirrorPolicy.isPublicGithubMirror(cand.mirrorPrefix)) {
                    GithubMirrorPolicy.SHARED_MIRROR_COOLDOWN.recordFailure(cand.mirrorPrefix, System.currentTimeMillis());
                }
            } finally {
                if (conn != null) {
                    if (cancel != null) cancel.conn.compareAndSet(conn, null);
                    conn.disconnect();
                }
            }
        }
        throw lastErr != null ? lastErr : new IOException(I18n.t(S.tplstore_err_bad_url));
    }

    static SyncResult syncRemoteTemplate(Context ctx, TemplateLogic.TemplateSpec existing,
                                         Distro.CancelToken cancel) throws IOException {
        if (existing == null || !existing.isRemote()) {
            throw new IOException(I18n.t(S.tplstore_err_no_remote));
        }
        FetchResult res = fetchRemoteTemplates(
            ctx, existing.remoteUrl, existing.remoteEtag, existing.remoteLastModified, cancel);
        if (res.notModified) {
            return new SyncResult(true, existing);
        }
        TemplateLogic.TemplateSpec matched = null;
        if (!existing.remoteEntryPath.isEmpty()) {
            for (TemplateLogic.TemplateSpec cand : res.templates) {
                if (existing.remoteEntryPath.equals(cand.remoteEntryPath)) { matched = cand; break; }
            }
            if (matched == null) {
                /* Branch/tag prefix folder name may change across updates; match by suffix after first '/'. */
                String tail = stripFirstSegment(existing.remoteEntryPath);
                for (TemplateLogic.TemplateSpec cand : res.templates) {
                    if (!tail.isEmpty() && tail.equals(stripFirstSegment(cand.remoteEntryPath))) {
                        matched = cand;
                        break;
                    }
                }
            }
        }
        if (matched == null) {
            for (TemplateLogic.TemplateSpec cand : res.templates) {
                if (existing.id.equals(cand.id)) { matched = cand; break; }
            }
        }
        if (matched == null) matched = res.templates.get(0);
        matched.id = existing.id;
        matched.builtin = false;
        save(ctx, matched);
        return new SyncResult(false, matched);
    }

    /* ======================== EXPORT & GUEST SNAPSHOT ======================== */

    static TemplateLogic.ExportReport exportInstanceToSpec(Context ctx, Instance inst,
                                                           String name, String desc, String author) {
        TemplateLogic.ExportInput in = new TemplateLogic.ExportInput();
        in.templateName = (name != null && !name.trim().isEmpty()) ? name.trim() : I18n.t(S.tplstore_export_inst_name, inst.name);
        in.templateId = TemplateLogic.safeTemplateId(in.templateName);
        in.description = desc != null ? desc.trim() : "";
        in.author = author != null ? author.trim() : "";
        in.username = inst.username;
        in.fakeRoot = inst.fakeRoot;
        in.lang = inst.lang != null ? inst.lang : "";
        in.zink = inst.zink;
        in.compatGlycin = inst.compatGlycin;
        in.compatSandbox = inst.compatSandbox;
        in.shell = inst.shell != null ? inst.shell : "";
        in.scale120 = inst.scale120;
        for (Map.Entry<String, Instance.AppOverride> e : inst.appOverrides.entrySet()) {
            if (e.getValue() != null && !e.getValue().isEmpty()) {
                in.appOverrides.put(e.getKey(), fromInstanceOverride(e.getValue()));
            }
        }
        for (Instance.CustomApp ca : inst.customApps) {
            if (ca != null && ca.key != null && !ca.key.isEmpty() && ca.exec != null && !ca.exec.isEmpty()) {
                in.customApps.add(fromInstanceCustomApp(ca));
            }
        }
        in.installed = NixStoreRepo.listInstalled(ctx, inst);
        in.allSources = NixStoreRepo.allSources(ctx);
        in.allCaches = Distro.getExtraCaches(ctx);
        in.nowMs = System.currentTimeMillis();
        return TemplateLogic.exportFromInstance(in);
    }

    /**
     * Safely writes a declarative JSON snapshot to <effectiveHome>/.config/oronix/template.json inside the guest rootfs,
     * rejecting any symlink or canonical-path escape along every directory component.
     */
    static String writeSnapshotToInstance(Instance inst, TemplateLogic.TemplateSpec spec) throws IOException {
        if (inst == null || spec == null) throw new IOException(I18n.t(S.tplstore_err_inst_or_tpl_invalid));
        File rootfs = inst.rootfsDir();
        if (!rootfs.isDirectory()) throw new IOException(I18n.t(S.tplstore_err_inst_dir_missing));
        String canonRoot = rootfs.getCanonicalPath();
        String guestHome = inst.effectiveHome();
        String guestPath = guestHome + "/.config/oronix/template.json";

        String[] dirSegs;
        if ("/root".equals(guestHome)) {
            dirSegs = new String[]{ "root", ".config", "oronix" };
        } else if (guestHome.startsWith("/home/") && guestHome.length() > 6 && guestHome.indexOf('/', 6) < 0) {
            dirSegs = new String[]{ "home", guestHome.substring(6), ".config", "oronix" };
        } else {
            throw new IOException(I18n.t(S.tplstore_err_home_invalid, guestHome));
        }

        File cur = rootfs;
        for (String seg : dirSegs) {
            cur = new File(cur, seg);
            if (existsLstat(cur)) {
                if (isSymlink(cur) || !cur.isDirectory()) {
                    throw new IOException(I18n.t(S.tplstore_err_symlink_seg, seg));
                }
            } else {
                if (!cur.mkdir()) throw new IOException(I18n.t(S.tplstore_err_mkdir_seg, seg));
                try { Os.chmod(cur.getPath(), 0755); } catch (Throwable ignored) {}
            }
            String cp = cur.getCanonicalPath();
            if (!cp.startsWith(canonRoot + "/")) throw new IOException(I18n.t(S.tplstore_err_path_escape));
        }

        File target = new File(cur, "template.json");
        if (existsLstat(target)) {
            try {
                StructStat st = Os.lstat(target.getPath());
                if (OsConstants.S_ISLNK(st.st_mode) || OsConstants.S_ISDIR(st.st_mode) || !OsConstants.S_ISREG(st.st_mode)) {
                    throw new IOException(I18n.t(S.tplstore_err_tpl_not_regular));
                }
            } catch (ErrnoException e) {
                throw new IOException(e.getMessage(), e);
            }
        }
        String canonTarget = target.getCanonicalPath();
        if (!canonTarget.startsWith(canonRoot + "/")) throw new IOException(I18n.t(S.tplstore_err_path_escape));

        byte[] content = TemplateLogic.serializeTemplateJson(spec, false).getBytes(StandardCharsets.UTF_8);
        byte[] rnd = new byte[8];
        new SecureRandom().nextBytes(rnd);
        StringBuilder suffix = new StringBuilder(16);
        for (byte b : rnd) suffix.append(String.format(Locale.US, "%02x", b & 0xff));
        File tmp = new File(cur, ".template.json." + suffix + ".tmp");
        FileDescriptor fd = null;
        try {
            fd = Os.open(tmp.getPath(),
                OsConstants.O_WRONLY | OsConstants.O_CREAT | OsConstants.O_EXCL | OsConstants.O_NOFOLLOW, 0644);
            Os.fchmod(fd, 0644);
            int off = 0;
            while (off < content.length) {
                int w = Os.write(fd, content, off, content.length - off);
                if (w <= 0) throw new IOException(I18n.t(S.tplstore_err_write_tpl));
                off += w;
            }
            Os.fsync(fd);
            Os.close(fd);
            fd = null;
            Os.rename(tmp.getPath(), target.getPath());
        } catch (ErrnoException | InterruptedIOException e) {
            throw new IOException(I18n.t(S.tplstore_err_safe_write_tpl, e.getMessage()), e);
        } finally {
            if (fd != null) {
                try { Os.close(fd); } catch (Throwable ignored) {}
            }
            if (existsLstat(tmp)) {
                try { Os.remove(tmp.getPath()); } catch (Throwable ignored) {}
            }
        }
        return guestPath;
    }

    /* ======================== MODEL CONVERSIONS & HELPERS ======================== */

    static TemplateLogic.TemplateAppOverride fromInstanceOverride(Instance.AppOverride src) {
        TemplateLogic.TemplateAppOverride dst = new TemplateLogic.TemplateAppOverride();
        dst.extraArgs = src.extraArgs != null ? src.extraArgs : "";
        dst.extraEnv = src.extraEnv != null ? src.extraEnv : "";
        dst.compatGlycin = src.compatGlycin;
        dst.compatSandbox = src.compatSandbox;
        dst.scale120 = DesktopLogic.clampScale120(src.scale120);
        dst.orientation = DesktopLogic.normalizeOrientation(src.orientation);
        dst.imeMode = DesktopLogic.normalizeImeModeOverride(src.imeMode);
        dst.disableAutoIme = src.disableAutoIme;
        dst.backMode = DesktopLogic.normalizeBackModeOverride(src.backMode);
        dst.windowSize = DesktopLogic.normalizeWindowSize(src.windowSize);
        dst.recipe = DesktopLogic.normalizeRecipeOverride(src.recipe);
        dst.hidden = src.hidden;
        return dst;
    }

    static Instance.AppOverride toInstanceOverride(TemplateLogic.TemplateAppOverride src) {
        Instance.AppOverride dst = new Instance.AppOverride();
        dst.extraArgs = src.extraArgs != null ? src.extraArgs : "";
        dst.extraEnv = src.extraEnv != null ? src.extraEnv : "";
        dst.compatGlycin = src.compatGlycin;
        dst.compatSandbox = src.compatSandbox;
        dst.scale120 = DesktopLogic.clampScale120(src.scale120);
        dst.orientation = DesktopLogic.normalizeOrientation(src.orientation);
        dst.imeMode = DesktopLogic.normalizeImeModeOverride(src.imeMode);
        dst.disableAutoIme = src.disableAutoIme;
        dst.backMode = DesktopLogic.normalizeBackModeOverride(src.backMode);
        dst.windowSize = DesktopLogic.normalizeWindowSize(src.windowSize);
        dst.recipe = DesktopLogic.normalizeRecipeOverride(src.recipe);
        dst.hidden = src.hidden;
        return dst;
    }

    static TemplateLogic.TemplateCustomApp fromInstanceCustomApp(Instance.CustomApp src) {
        return new TemplateLogic.TemplateCustomApp(src.key, src.name, src.exec, src.terminal, src.workDir);
    }

    static Instance.CustomApp toInstanceCustomApp(TemplateLogic.TemplateCustomApp src) {
        Instance.CustomApp dst = new Instance.CustomApp();
        dst.key = src.key;
        dst.name = src.name;
        dst.exec = src.exec;
        dst.terminal = src.terminal;
        dst.workDir = src.workDir;
        return dst;
    }

    static String readCappedUtf8(InputStream in, int maxBytes, Distro.CancelToken cancel) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) {
            if (cancel != null) cancel.check();
            if (bos.size() + n > maxBytes) throw new IOException(I18n.t(S.tplstore_err_file_mb_limit, maxBytes / 1048576));
            bos.write(buf, 0, n);
        }
        return bos.toString(StandardCharsets.UTF_8.name());
    }

    private static File safeTemplateFile(Context ctx, String safeId) throws IOException {
        File dir = templatesDir(ctx);
        String canonDir = dir.getCanonicalPath();
        File f = new File(dir, safeId + ".json");
        if (!f.getCanonicalPath().equals(canonDir + "/" + safeId + ".json")) {
            throw new IOException(I18n.t(S.tplstore_err_bad_id));
        }
        return f;
    }

    private static String stripFirstSegment(String path) {
        if (path == null) return "";
        int slash = path.indexOf('/');
        return slash >= 0 && slash + 1 < path.length() ? path.substring(slash + 1) : path;
    }

    private static boolean existsLstat(File f) {
        try {
            Os.lstat(f.getPath());
            return true;
        } catch (Throwable e) {
            return false;
        }
    }

    private static boolean isSymlink(File f) {
        try {
            return OsConstants.S_ISLNK(Os.lstat(f.getPath()).st_mode);
        } catch (Throwable e) {
            return false;
        }
    }
}
