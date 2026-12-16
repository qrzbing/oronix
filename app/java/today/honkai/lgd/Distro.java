package today.honkai.lgd;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.os.Build;
import android.os.Environment;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.webkit.WebSettings;
import java.io.*;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.URL;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import org.json.JSONArray;
import org.json.JSONObject;

final class Distro {
    static final String PREFS = "lgd_prefs";
    static final String KEY_MIRROR = "mirror";
    static final String KEY_PROXY = "proxy";
    static final String KEY_BINDS = "binds";
    static final String KEY_LANG = "lang";
    static final String KEY_VK_ICD = "vk_icd";
    static final String KEY_ZINK = "zink";
    static final String KEY_THEME = "theme";
    static final String KEY_COMPAT_GLYCIN = "compat_glycin";
    static final String KEY_COMPAT_SANDBOX = "compat_sandbox";
    static final String KEY_CUSTOM_MIRRORS = "custom_mirrors";
    static final String KEY_SYNC_MIRRORS = "sync_mirrors";
    static final String KEY_USER_AGENT = "user_agent";

    static final String ID_NIX = "nix";
    static final String THEME_SYSTEM = "system";
    static final String THEME_LIGHT = "light";
    static final String THEME_DARK = "dark";

    static final String OPENGL_DRIVER_LINK = "/run/opengl-driver";
    static final String OPENGL_DRIVER_STATE = "/root/.local/state/lgd/opengl-driver";
    static final String DEFAULT_VK_ICD = OPENGL_DRIVER_LINK + "/share/vulkan/icd.d/freedreno_icd.aarch64.json";
    static final String FALLBACK_VK_ICD = "/opt/turnip/freedreno_icd.aarch64.json";
    static final String EGL_MESA_VENDOR = OPENGL_DRIVER_LINK + "/share/glvnd/egl_vendor.d/50_mesa.json";
    static final String DRI_DRIVERS_DIR = OPENGL_DRIVER_LINK + "/lib/dri";
    static final String DEFAULT_FONTS_BIND = "/system/fonts:/usr/share/fonts/android";
    static final String DEFAULT_FONTS_CONF = "/etc/fonts/lgd-fonts.conf";
    static final String STATE_FONTS_CONF = "/root/.local/state/lgd/fonts.conf";
    static final String MIRROR_TUNA = MirrorLogic.ID_TUNA;
    static final String ACCEPT_BROWSER = "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8";

    private static final String[] DBUS_CONF_CANDIDATES = {
        "/root/.nix-profile/share/dbus-1/session.conf",
        "/nix/var/nix/profiles/default/share/dbus-1/session.conf"
    };

    private static final String DEFAULT_FONTS_CONF_XML =
        "<?xml version=\"1.0\"?>\n"
        + "<!DOCTYPE fontconfig SYSTEM \"urn:fontconfig:fonts.dtd\">\n"
        + "<fontconfig>\n"
        + "  <dir>/usr/share/fonts/android</dir>\n"
        + "  <dir>/root/.nix-profile/share/fonts</dir>\n"
        + "  <dir>/usr/share/fonts</dir>\n"
        + "  <dir>/root/.local/share/fonts</dir>\n"
        + "  <cachedir>/root/.cache/fontconfig</cachedir>\n"
        + "  <include ignore_missing=\"yes\">/root/.nix-profile/etc/fonts/conf.d</include>\n"
        + "  <alias><family>sans-serif</family><prefer><family>Noto Sans</family><family>Noto Sans CJK SC</family><family>Roboto</family></prefer></alias>\n"
        + "  <alias><family>serif</family><prefer><family>Noto Serif</family><family>Noto Serif CJK SC</family></prefer></alias>\n"
        + "  <alias><family>monospace</family><prefer><family>JetBrains Mono</family><family>Droid Sans Mono</family><family>Noto Sans Mono</family><family>Noto Sans Mono CJK SC</family><family>Noto Sans CJK SC</family></prefer></alias>\n"
        + "</fontconfig>\n";

    private static final String NIX_PROFILE_SH =
        "export NIX_REMOTE=\n"
        + "export SSL_CERT_FILE=/etc/ssl/certs/ca-certificates.crt\n"
        + "export NIX_SSL_CERT_FILE=/etc/ssl/certs/ca-certificates.crt\n"
        + "export GC_NPROCS=\"${GC_NPROCS:-$(nproc 2>/dev/null || echo 1)}\"\n"
        + "case \":${PATH:-}:\" in\n"
        + "  *:/root/.nix-profile/bin:*) ;;\n"
        + "  *) export PATH=\"/root/.nix-profile/bin:/nix/var/nix/profiles/default/bin:${PATH:-/usr/bin:/bin}\" ;;\n"
        + "esac\n"
        + "case \":${XDG_DATA_DIRS:-}:\" in\n"
        + "  *:/root/.local/share:*) ;;\n"
        + "  *) export XDG_DATA_DIRS=\"/root/.local/share:/root/.nix-profile/share:/nix/var/nix/profiles/default/share:/usr/local/share:/usr/share${XDG_DATA_DIRS:+:$XDG_DATA_DIRS}\" ;;\n"
        + "esac\n"
        + "for _lgd_gs in /root/.nix-profile/share/gsettings-schemas/*/glib-2.0/schemas; do\n"
        + "  if [ -d \"$_lgd_gs\" ]; then\n"
        + "    _lgd_gd=\"${_lgd_gs%/glib-2.0/schemas}\"\n"
        + "    case \":${XDG_DATA_DIRS}:\" in\n"
        + "      *:\"$_lgd_gd\":*) ;;\n"
        + "      *) export XDG_DATA_DIRS=\"$_lgd_gd:$XDG_DATA_DIRS\" ;;\n"
        + "    esac\n"
        + "  fi\n"
        + "done\n"
        + "unset _lgd_gs _lgd_gd\n"
        + "if [ -z \"${FONTCONFIG_FILE:-}\" ]; then\n"
        + "  if [ -r " + STATE_FONTS_CONF + " ]; then\n"
        + "    export FONTCONFIG_FILE=" + STATE_FONTS_CONF + "\n"
        + "  elif [ -r " + DEFAULT_FONTS_CONF + " ]; then\n"
        + "    export FONTCONFIG_FILE=" + DEFAULT_FONTS_CONF + "\n"
        + "  fi\n"
        + "fi\n"
        + "if [ -z \"${LOCALE_ARCHIVE:-}\" ] && [ -r /root/.nix-profile/lib/locale/locale-archive ]; then\n"
        + "  export LOCALE_ARCHIVE=/root/.nix-profile/lib/locale/locale-archive\n"
        + "fi\n"
        + "if [ -x /root/.nix-profile/bin/bash ]; then\n"
        + "  export SHELL=/root/.nix-profile/bin/bash\n"
        + "fi\n";

    private static volatile String cachedDefaultUa;

    static SharedPreferences prefs(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    static String getMirror(Context ctx) { return prefs(ctx).getString(KEY_MIRROR, MIRROR_TUNA); }
    static String getProxy(Context ctx) { return prefs(ctx).getString(KEY_PROXY, "").trim(); }
    static String getLang(Context ctx) { return DesktopLogic.sanitizeLang(prefs(ctx).getString(KEY_LANG, "")); }
    static String getVkIcd(Context ctx) { return prefs(ctx).getString(KEY_VK_ICD, "").trim(); }
    static boolean isZinkEnabled(Context ctx) { return prefs(ctx).getBoolean(KEY_ZINK, true); }
    static String getTheme(Context ctx) { return prefs(ctx).getString(KEY_THEME, THEME_SYSTEM); }
    static boolean isCompatGlycin(Context ctx) { return prefs(ctx).getBoolean(KEY_COMPAT_GLYCIN, true); }
    static boolean isCompatSandbox(Context ctx) { return prefs(ctx).getBoolean(KEY_COMPAT_SANDBOX, true); }
    static boolean isSyncMirrorsEnabled(Context ctx) { return prefs(ctx).getBoolean(KEY_SYNC_MIRRORS, true); }
    static String getCustomUserAgent(Context ctx) {
        return MirrorLogic.sanitizeHeaderValue(prefs(ctx).getString(KEY_USER_AGENT, ""));
    }

    static void setMirror(Context ctx, String v) { prefs(ctx).edit().putString(KEY_MIRROR, v).apply(); }
    static void setProxy(Context ctx, String v) { prefs(ctx).edit().putString(KEY_PROXY, v != null ? v.trim() : "").apply(); }
    static void setBindsRaw(Context ctx, String v) { prefs(ctx).edit().putString(KEY_BINDS, v != null ? v : "").apply(); }
    static void setLang(Context ctx, String v) { prefs(ctx).edit().putString(KEY_LANG, DesktopLogic.sanitizeLang(v)).apply(); }
    static void setVkIcd(Context ctx, String v) { prefs(ctx).edit().putString(KEY_VK_ICD, v != null ? v.trim() : "").apply(); }
    static void setZinkEnabled(Context ctx, boolean v) { prefs(ctx).edit().putBoolean(KEY_ZINK, v).apply(); }
    static void setTheme(Context ctx, String v) { prefs(ctx).edit().putString(KEY_THEME, v).apply(); }
    static void setCompatGlycin(Context ctx, boolean v) { prefs(ctx).edit().putBoolean(KEY_COMPAT_GLYCIN, v).apply(); }
    static void setCompatSandbox(Context ctx, boolean v) { prefs(ctx).edit().putBoolean(KEY_COMPAT_SANDBOX, v).apply(); }
    static void setSyncMirrorsEnabled(Context ctx, boolean v) { prefs(ctx).edit().putBoolean(KEY_SYNC_MIRRORS, v).apply(); }
    static void setCustomUserAgent(Context ctx, String v) {
        prefs(ctx).edit().putString(KEY_USER_AGENT, MirrorLogic.sanitizeHeaderValue(v)).apply();
    }

    static String defaultBrowserUserAgent(Context ctx) {
        String cached = cachedDefaultUa;
        if (cached != null) return cached;
        String ua = "";
        try {
            if (ctx != null) ua = MirrorLogic.sanitizeHeaderValue(WebSettings.getDefaultUserAgent(ctx.getApplicationContext()));
        } catch (Throwable ignored) {}
        if (ua.isEmpty()) {
            ua = "Mozilla/5.0 (Linux; Android " + Build.VERSION.RELEASE
                + "; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36";
        }
        cachedDefaultUa = ua;
        return ua;
    }

    static String effectiveUserAgent(Context ctx) {
        String custom = ctx != null ? getCustomUserAgent(ctx) : "";
        return !custom.isEmpty() ? custom : defaultBrowserUserAgent(ctx);
    }

    static List<MirrorLogic.MirrorSpec> getCustomMirrors(Context ctx) {
        List<MirrorLogic.MirrorSpec> out = new ArrayList<>();
        String raw = prefs(ctx).getString(KEY_CUSTOM_MIRRORS, "");
        if (raw == null || raw.isEmpty()) return out;
        try {
            JSONArray arr = new JSONArray(raw);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                MirrorLogic.MirrorSpec m = new MirrorLogic.MirrorSpec(
                    o.optString("id", ""), o.optString("name", ""), o.optString("baseUrl", ""),
                    o.optString("alpine", ""), o.optString("nix", ""), false);
                if (!m.id.isEmpty() && !MirrorLogic.isBuiltinId(m.id) && m.hasAnyUrl()) out.add(m);
            }
        } catch (Throwable ignored) {}
        return out;
    }

    static void saveCustomMirrors(Context ctx, List<MirrorLogic.MirrorSpec> list) {
        JSONArray arr = new JSONArray();
        if (list != null) {
            for (MirrorLogic.MirrorSpec m : list) {
                try {
                    JSONObject o = new JSONObject();
                    o.put("id", m.id);
                    o.put("name", m.name);
                    if (!m.baseUrl.isEmpty()) o.put("baseUrl", m.baseUrl);
                    if (!m.alpine.isEmpty()) o.put("alpine", m.alpine);
                    if (!m.nix.isEmpty()) o.put("nix", m.nix);
                    arr.put(o);
                } catch (Throwable ignored) {}
            }
        }
        prefs(ctx).edit().putString(KEY_CUSTOM_MIRRORS, arr.toString()).apply();
    }

    static MirrorLogic.MirrorSpec activeMirror(Context ctx) {
        return MirrorLogic.find(getCustomMirrors(ctx), getMirror(ctx));
    }

    static MirrorLogic.MirrorSpec effectiveMirror(Context ctx, Instance inst) {
        if (inst != null && inst.mirrorId != null && !inst.mirrorId.isEmpty()
                && !MirrorLogic.MIRROR_MANUAL.equals(inst.mirrorId)) {
            return MirrorLogic.find(getCustomMirrors(ctx), inst.mirrorId);
        }
        return activeMirror(ctx);
    }

    static boolean isManualMirror(Context ctx, Instance inst) {
        if (inst != null && MirrorLogic.MIRROR_MANUAL.equals(inst.mirrorId)) return true;
        if (inst != null && inst.mirrorId != null && !inst.mirrorId.isEmpty()) return false;
        return !isSyncMirrorsEnabled(ctx);
    }

    static String defaultBinds() {
        return Environment.getExternalStorageDirectory().getAbsolutePath() + ":/mnt/sdcard\n"
            + DEFAULT_FONTS_BIND;
    }

    static String getBindsRaw(Context ctx) {
        SharedPreferences sp = prefs(ctx);
        return sp.contains(KEY_BINDS) ? sp.getString(KEY_BINDS, "") : defaultBinds();
    }

    static String[] parseBinds(String raw) {
        if (raw == null || raw.isEmpty()) return new String[0];
        List<String> out = new ArrayList<>();
        for (String line : raw.split("\\r?\\n")) {
            String s = line.trim();
            if (s.isEmpty() || s.startsWith("#")) continue;
            int c = s.indexOf(':');
            if (c <= 0 || c >= s.length() - 1) continue;
            if (!s.substring(c + 1).startsWith("/")) continue;
            out.add(s);
        }
        return out.toArray(new String[0]);
    }

    static String mirrorLabel(Context ctx) {
        return activeMirror(ctx).name;
    }

    static String themeLabel(String t) {
        if (THEME_LIGHT.equals(t)) return "浅色";
        if (THEME_DARK.equals(t)) return "深色";
        return "跟随系统";
    }

    static String deviceAbi() {
        for (String abi : Build.SUPPORTED_64_BIT_ABIS) {
            if ("arm64-v8a".equals(abi) || "x86_64".equals(abi)) return abi;
        }
        return Build.SUPPORTED_ABIS.length > 0 ? Build.SUPPORTED_ABIS[0] : "unknown";
    }

    static boolean isSupportedAbi() {
        String abi = deviceAbi();
        return "arm64-v8a".equals(abi) || "x86_64".equals(abi);
    }

    static File imagesDir(Context ctx) {
        return new File(ctx.getApplicationContext().getFilesDir(), "images");
    }

    /* Stage-0 bootstrap uses the frozen Alpine minirootfs tarball (kept under alpine.tar.gz for cache reuse). */
    static File cachedBootstrapTar(Context ctx) {
        return new File(imagesDir(ctx), "alpine.tar.gz");
    }

    static boolean isBootstrapCached(Context ctx) {
        File f = cachedBootstrapTar(ctx);
        return f.isFile() && f.length() > 1024;
    }

    static void deleteBootstrapCache(Context ctx) {
        cachedBootstrapTar(ctx).delete();
    }

    interface InstallListener {
        void onStage(String text, int percent);
    }

    static File ensureBootstrapTar(Context ctx, boolean forceDownload, InstallListener listener) throws IOException {
        File dest = cachedBootstrapTar(ctx);
        if (!forceDownload && dest.isFile() && dest.length() > 1024) return dest;
        String url = MirrorLogic.bootstrapDownloadUrl(activeMirror(ctx), deviceAbi());
        if (url == null) throw new IOException("当前 CPU 架构不受支持: " + deviceAbi());
        imagesDir(ctx).mkdirs();
        File part = new File(imagesDir(ctx), dest.getName() + ".part");
        Proxy proxy = parseProxy(getProxy(ctx));
        listener.onStage("正在下载引导环境 [" + mirrorLabel(ctx) + "]...", 0);
        try {
            downloadWithRedirects(ctx, url, part, proxy, (done, total) -> {
                int pct = total > 0 ? (int) ((done * 58L) / total) : 0;
                String msg = total > 0
                    ? String.format(Locale.US, "下载中 %.1f / %.1f MB", done / 1048576.0, total / 1048576.0)
                    : String.format(Locale.US, "下载中 %.1f MB", done / 1048576.0);
                listener.onStage(msg, Math.min(58, pct));
            });
            dest.delete();
            if (!part.renameTo(dest)) throw new IOException("无法保存引导镜像缓存");
            return dest;
        } catch (IOException e) {
            part.delete();
            throw e;
        }
    }

    static Instance createInstance(Context ctx, String customName, InstallListener listener) throws IOException {
        File tar = ensureBootstrapTar(ctx, false, listener);
        String name = (customName != null && !customName.trim().isEmpty()) ? customName.trim() : "Nix";
        String id = InstanceStore.uniqueId(ctx, name);
        File rootfs = new File(InstanceStore.instancesRoot(ctx), id);
        if (rootfs.exists()) deleteRecursive(rootfs);
        rootfs.mkdirs();

        Instance inst = new Instance();
        inst.id = id;
        inst.name = name;
        inst.distroId = ID_NIX;
        inst.imageId = ID_NIX;
        inst.rootfsPath = rootfs.getAbsolutePath();
        inst.shell = "/bin/bash";

        try {
            extractInto(ctx, tar, inst, listener);
        } catch (IOException e) {
            deleteRecursive(rootfs);
            throw e;
        }
        InstanceStore.upsert(ctx, inst);
        listener.onStage("创建完成", 100);
        return inst;
    }

    static void reinstallInstance(Context ctx, Instance inst, InstallListener listener) throws IOException {
        File tar = ensureBootstrapTar(ctx, false, listener);
        File rootfs = inst.rootfsDir();
        listener.onStage("正在清理旧文件...", 60);
        deleteRecursive(rootfs);
        rootfs.mkdirs();
        extractInto(ctx, tar, inst, listener);
        inst.cachedAppCount = -1;
        inst.cachedSizeBytes = -1;
        InstanceStore.upsert(ctx, inst);
        listener.onStage("重置完成", 100);
    }

    private static void extractInto(Context ctx, File tar, Instance inst, InstallListener listener) throws IOException {
        File rootfs = inst.rootfsDir();
        listener.onStage("正在解压 " + inst.name + "...", 62);
        TarGzExtractor.extract(tar, rootfs, (done, total, files) -> {
            int pct = total > 0 ? 62 + (int) ((done * 28L) / total) : 76;
            listener.onStage("解压中 (" + files + " 个文件)...", Math.min(90, pct));
        });
        try { Os.chmod(rootfs.getPath(), 0755); } catch (Throwable ignored) {}

        listener.onStage("正在写入基础配置...", 91);
        new File(rootfs, "dev/shm").mkdirs();
        new File(rootfs, "tmp").mkdirs();
        new File(rootfs, "root").mkdirs();
        new File(rootfs, "nix/store").mkdirs();
        new File(rootfs, "nix/var/nix").mkdirs();

        /* Configure Alpine apk repositories once for the frozen Stage-0 bootstrap. */
        File repo = new File(rootfs, "etc/apk/repositories");
        if (repo.getParentFile() != null) repo.getParentFile().mkdirs();
        String base = MirrorLogic.alpineBase(effectiveMirror(ctx, inst));
        writeTextIfChanged(repo, base + "/v3.21/main\n" + base + "/v3.21/community\n");

        inst.shell = InstanceStore.detectShell(rootfs, "/bin/sh");
        syncRuntimeConfig(ctx, inst);

        listener.onStage("正在安装 Nix 引导环境...", 94);
        runGuestCmd(ctx, rootfs, inst.effectiveProxy(ctx),
            "apk update && apk add --no-cache nix ca-certificates bash git coreutils xz tar && update-ca-certificates");
        inst.shell = InstanceStore.detectShell(rootfs, "/bin/bash");
        syncRuntimeConfig(ctx, inst);
    }

    static void syncRuntimeConfig(Context ctx, Instance inst) {
        File rootfs = inst.rootfsDir();
        if (!rootfs.isDirectory()) return;
        syncResolvConf(ctx, rootfs);
        syncOpenGlDriverLink(rootfs);
        syncGuestBaseFiles(rootfs);
        syncPackageMirrors(ctx, inst);
        syncGuestProxy(inst.effectiveProxy(ctx), rootfs);
        syncGuestLocale(inst.effectiveLang(ctx), rootfs);
        syncGuestGpu(inst.effectiveVkIcd(ctx), inst.effectiveZink(ctx), rootfs);
        syncGuestCompat(inst.effectiveCompatGlycin(ctx), inst.effectiveCompatSandbox(ctx), rootfs);
        for (String spec : inst.effectiveBinds(ctx)) {
            String guest = spec.substring(spec.indexOf(':') + 1);
            if (guest.equals("/proc") || guest.startsWith("/proc/")
                || guest.equals("/sys") || guest.startsWith("/sys/")
                || guest.equals("/dev") || guest.startsWith("/dev/")) continue;
            File mp = new File(rootfs, guest.substring(1));
            if (!mp.exists()) mp.mkdirs();
        }
    }

    static void syncAllInstalled(Context ctx) {
        for (Instance inst : InstanceStore.list(ctx)) {
            syncRuntimeConfig(ctx, inst);
        }
    }

    private static void syncOpenGlDriverLink(File rootfs) {
        try {
            File target = AppCatalog.resolveGuestPath(rootfs, OPENGL_DRIVER_STATE);
            if (target == null || !target.exists()) return;
            File link = new File(rootfs, OPENGL_DRIVER_LINK.substring(1));
            try {
                Os.lstat(link.getPath());
                return;
            } catch (ErrnoException e) {
                if (e.errno != OsConstants.ENOENT) return;
            }
            if (link.getParentFile() != null) link.getParentFile().mkdirs();
            Os.symlink(OPENGL_DRIVER_STATE, link.getPath());
        } catch (Throwable ignored) {}
    }

    private static void syncGuestBaseFiles(File rootfs) {
        try {
            File etc = new File(rootfs, "etc");
            etc.mkdirs();
            File mid = new File(etc, "machine-id");
            String curMid = mid.isFile() ? new String(Files.readAllBytes(mid.toPath()), StandardCharsets.UTF_8).trim() : "";
            if (curMid.length() != 32) {
                writeTextIfChanged(mid, UUID.randomUUID().toString().replace("-", "") + "\n");
                try { Os.chmod(mid.getPath(), 0644); } catch (Throwable ignored) {}
            }
            File fontsDir = new File(etc, "fonts");
            if (!isSymlink(fontsDir)) {
                fontsDir.mkdirs();
                writeTextIfChanged(new File(fontsDir, "lgd-fonts.conf"), DEFAULT_FONTS_CONF_XML);
            }
            syncDbusSessionConf(rootfs, etc);
        } catch (Throwable ignored) {}
    }

    private static void syncDbusSessionConf(File rootfs, File etc) throws IOException {
        File src = null;
        for (String cand : DBUS_CONF_CANDIDATES) {
            File f = AppCatalog.resolveGuestPath(rootfs, cand);
            if (f != null && f.isFile()) { src = f; break; }
        }
        if (src == null) return;
        String raw = new String(Files.readAllBytes(src.toPath()), StandardCharsets.UTF_8);
        String stripped = MirrorLogic.stripDbusSelfInclude(raw);
        if (stripped.isEmpty()) return;
        File dbusDir = new File(etc, "dbus-1");
        if (isSymlink(dbusDir)) {
            try { Os.remove(dbusDir.getPath()); } catch (Throwable ignored) {}
        }
        dbusDir.mkdirs();
        File dst = new File(dbusDir, "session.conf");
        if (isSymlink(dst)) {
            try { Os.remove(dst.getPath()); } catch (Throwable ignored) {}
        }
        writeTextIfChanged(dst, stripped);
        try { Os.chmod(dst.getPath(), 0644); } catch (Throwable ignored) {}
    }

    private static void syncGuestCompat(boolean disableGlycinSandbox, boolean disableAppSandbox, File rootfs) {
        try {
            File profDir = new File(rootfs, "etc/profile.d");
            profDir.mkdirs();
            File pf = new File(profDir, "lgd-compat.sh");
            String body = DesktopLogic.buildCompatProfile(disableGlycinSandbox, disableAppSandbox);
            if (!body.isEmpty()) writeTextIfChanged(pf, body);
            else pf.delete();
            /* Only activates when PortalBridge placed /run/user/0/bin/xdg-open for an instance with dbus-daemon. */
            writeTextIfChanged(new File(profDir, "lgd-portal.sh"),
                "if [ -x /run/user/0/bin/xdg-open ]; then\n"
                + "  case \":${PATH:-}:\" in\n"
                + "    *:/run/user/0/bin:*) ;;\n"
                + "    *) export PATH=\"/run/user/0/bin:${PATH:-/usr/bin:/bin}\" ;;\n"
                + "  esac\n"
                + "  export BROWSER=\"${BROWSER:-/run/user/0/bin/xdg-open}\"\n"
                + "  export GTK_USE_PORTAL=\"${GTK_USE_PORTAL:-1}\"\n"
                + "fi\n");
        } catch (Throwable ignored) {}
    }

    static void syncPackageMirrors(Context ctx, Instance inst) {
        if (inst == null) return;
        File rootfs = inst.rootfsDir();
        boolean manual = isManualMirror(ctx, inst);
        MirrorLogic.MirrorSpec m = effectiveMirror(ctx, inst);
        try {
            if (!manual) {
                File nixDir = new File(rootfs, "etc/nix");
                nixDir.mkdirs();
                writeTextIfChanged(new File(nixDir, "nix.conf"), MirrorLogic.buildNixConf(m));
            }
            File profDir = new File(rootfs, "etc/profile.d");
            profDir.mkdirs();
            writeTextIfChanged(new File(profDir, "zz-lgd-nix.sh"), NIX_PROFILE_SH);
            File bashrc = new File(rootfs, "root/.bashrc");
            if (!bashrc.exists()) {
                writeTextIfChanged(bashrc, "[ -f /etc/profile ] && . /etc/profile\nexport PS1='[nix:\\w]# '\n");
            }
        } catch (Throwable ignored) {}
    }

    private static void syncGuestProxy(String p, File rootfs) {
        File profDir = new File(rootfs, "etc/profile.d");
        profDir.mkdirs();
        File pf = new File(profDir, "lgd-proxy.sh");
        try {
            if (p == null || p.isEmpty()) {
                pf.delete();
            } else {
                String url = DesktopLogic.shQuote(p.contains("://") ? p : ("http://" + p));
                writeTextIfChanged(pf,
                    "export http_proxy=" + url + "\n"
                    + "export https_proxy=" + url + "\n"
                    + "export HTTP_PROXY=" + url + "\n"
                    + "export HTTPS_PROXY=" + url + "\n"
                    + "export NO_PROXY='127.0.0.1,localhost'\n");
            }
        } catch (Throwable ignored) {}
    }

    private static void syncGuestLocale(String lang, File rootfs) {
        try {
            File profDir = new File(rootfs, "etc/profile.d");
            profDir.mkdirs();
            /* Sorts after Alpine's 20locale.sh so LANG overrides the default C.UTF-8. */
            File pf = new File(profDir, "lgd-locale.sh");
            String body = DesktopLogic.buildLocaleProfile(lang);
            if (!body.isEmpty()) {
                writeTextIfChanged(pf, body);
                try { Os.chmod(pf.getPath(), 0644); } catch (Throwable ignored) {}
            } else {
                pf.delete();
            }
        } catch (Throwable ignored) {}
    }

    private static void syncGuestGpu(String icd, boolean zink, File rootfs) {
        File profDir = new File(rootfs, "etc/profile.d");
        profDir.mkdirs();
        File pf = new File(profDir, "lgd-gpu.sh");
        try {
            if (icd == null || icd.isEmpty()) {
                pf.delete();
                return;
            }
            StringBuilder sb = new StringBuilder();
            sb.append("export VK_DRIVER_FILES=").append(DesktopLogic.shQuote(icd)).append('\n');
            if (zink) {
                File eglVendor = AppCatalog.resolveGuestPath(rootfs, EGL_MESA_VENDOR);
                if (eglVendor != null && eglVendor.isFile()) {
                    sb.append("export __EGL_VENDOR_LIBRARY_FILENAMES=\"${__EGL_VENDOR_LIBRARY_FILENAMES:-")
                        .append(EGL_MESA_VENDOR).append("}\"\n");
                }
                File driDir = AppCatalog.resolveGuestPath(rootfs, DRI_DRIVERS_DIR);
                if (driDir != null && driDir.isDirectory()) {
                    sb.append("export LIBGL_DRIVERS_PATH=\"${LIBGL_DRIVERS_PATH:-")
                        .append(DRI_DRIVERS_DIR).append("}\"\n");
                }
                sb.append("export MESA_LOADER_DRIVER_OVERRIDE=zink\n");
                sb.append("export GALLIUM_DRIVER=zink\n");
                /* libzinkkopper.so passes through transparently on musl, so it is safe to export globally. */
                sb.append("if [ -r ").append(DesktopLogic.ZINK_SHIM_GUEST).append(" ]; then\n")
                    .append("  case \":${LD_PRELOAD:-}:\" in\n")
                    .append("    *:").append(DesktopLogic.ZINK_SHIM_GUEST).append(":*) ;;\n")
                    .append("    *) export LD_PRELOAD=\"").append(DesktopLogic.ZINK_SHIM_GUEST).append("${LD_PRELOAD:+:$LD_PRELOAD}\" ;;\n")
                    .append("  esac\n")
                    .append("fi\n");
            }
            writeTextIfChanged(pf, sb.toString());
        } catch (Throwable ignored) {}
    }

    private static void syncResolvConf(Context ctx, File rootfs) {
        StringBuilder sb = new StringBuilder();
        try {
            ConnectivityManager cm = (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm != null) {
                Network net = cm.getActiveNetwork();
                LinkProperties lp = net != null ? cm.getLinkProperties(net) : null;
                if (lp != null) {
                    for (InetAddress addr : lp.getDnsServers()) {
                        if (addr instanceof Inet4Address) {
                            sb.append("nameserver ").append(addr.getHostAddress()).append('\n');
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}
        if (sb.length() == 0) sb.append("nameserver 223.5.5.5\nnameserver 8.8.8.8\n");
        try {
            File etc = new File(rootfs, "etc");
            etc.mkdirs();
            File rc = new File(etc, "resolv.conf");
            if (isSymlink(rc)) {
                try { Os.remove(rc.getPath()); } catch (Throwable ignored) {}
            }
            writeTextIfChanged(rc, sb.toString());
        } catch (Throwable ignored) {}
    }

    /** Returns null when unset so URL.openConnection() honors Android's system/Wi-Fi proxy. */
    static Proxy parseProxy(String spec) {
        if (spec == null || spec.trim().isEmpty()) return null;
        String s = spec.trim();
        if (s.startsWith("http://")) s = s.substring(7);
        else if (s.startsWith("https://")) s = s.substring(8);
        int slash = s.indexOf('/');
        if (slash >= 0) s = s.substring(0, slash);
        int colon = s.lastIndexOf(':');
        if (colon <= 0 || colon >= s.length() - 1) return null;
        try {
            return new Proxy(Proxy.Type.HTTP,
                InetSocketAddress.createUnresolved(s.substring(0, colon), Integer.parseInt(s.substring(colon + 1))));
        } catch (Throwable e) {
            return null;
        }
    }

    static void deleteRecursive(File f) {
        if (f == null) return;
        try {
            int mode = Os.lstat(f.getPath()).st_mode;
            if (OsConstants.S_ISLNK(mode) || !OsConstants.S_ISDIR(mode)) {
                Os.remove(f.getPath());
                return;
            }
            if ((mode & 0700) != 0700) {
                try { Os.chmod(f.getPath(), mode | 0700); } catch (Throwable ignored) {}
            }
        } catch (Throwable e) {
            return;
        }
        File[] children = f.listFiles();
        if (children != null) {
            for (File c : children) deleteRecursive(c);
        }
        f.delete();
    }

    private interface DlProgress { void onBytes(long done, long total); }

    private static HttpURLConnection openFollowingRedirects(Context ctx, String urlStr, Proxy proxy,
                                                            String accept) throws IOException {
        String cur = MirrorLogic.normalizeUrl(urlStr);
        if (cur.isEmpty()) throw new IOException("不支持的 URL（仅支持 http/https）");
        String ua = effectiveUserAgent(ctx);
        String lang = MirrorLogic.buildAcceptLanguage(Locale.getDefault());
        for (int hops = 0; hops < 8; hops++) {
            URL u = new URL(cur);
            HttpURLConnection conn = (HttpURLConnection) (proxy != null ? u.openConnection(proxy) : u.openConnection());
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(30000);
            conn.setInstanceFollowRedirects(false);
            conn.setRequestProperty("User-Agent", ua);
            conn.setRequestProperty("Accept", accept);
            conn.setRequestProperty("Accept-Language", lang);
            int code;
            try {
                code = conn.getResponseCode();
            } catch (UnknownHostException e) {
                conn.disconnect();
                String hostMsg = (e.getMessage() != null && !e.getMessage().isEmpty()) ? e.getMessage() : u.getHost();
                throw new IOException("DNS 解析失败：" + hostMsg
                    + "（请检查应用联网权限、私人 DNS，或在「设置 → HTTP 代理」填入代理）", e);
            }
            if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                String loc = conn.getHeaderField("Location");
                conn.disconnect();
                if (loc == null) throw new IOException("Redirect without Location");
                String next = new URL(u, loc).toString();
                if (!next.startsWith("http://") && !next.startsWith("https://")) {
                    throw new IOException("Unsafe redirect scheme");
                }
                cur = next;
                continue;
            }
            if (code != 200) {
                conn.disconnect();
                if (code == 403) {
                    throw new IOException("HTTP 403（镜像站拒绝访问或当前网段受限，请在「镜像源」切换其他镜像）: " + cur);
                }
                throw new IOException("HTTP " + code + " for " + cur);
            }
            return conn;
        }
        throw new IOException("Too many redirects");
    }

    private static void downloadWithRedirects(Context ctx, String urlStr, File dest,
                                              Proxy proxy, DlProgress cb) throws IOException {
        HttpURLConnection conn = openFollowingRedirects(ctx, urlStr, proxy, ACCEPT_BROWSER);
        long total = conn.getContentLengthLong();
        try (InputStream in = new BufferedInputStream(conn.getInputStream(), 65536);
             OutputStream out = new BufferedOutputStream(new FileOutputStream(dest), 65536)) {
            byte[] buf = new byte[65536];
            long done = 0, lastCb = 0;
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                done += n;
                if (done - lastCb >= 65536) {
                    cb.onBytes(done, total);
                    lastCb = done;
                }
            }
            cb.onBytes(done, total);
        } finally {
            conn.disconnect();
        }
    }

    private static void runGuestCmd(Context ctx, File rootfs, String proxy, String cmd) throws IOException {
        String lkernel = ctx.getApplicationInfo().nativeLibraryDir + "/liblkernel.so";
        String full = (proxy != null && !proxy.isEmpty())
            ? ("export http_proxy=" + DesktopLogic.shQuote(proxy.contains("://") ? proxy : ("http://" + proxy))
                + " https_proxy=\"$http_proxy\" HTTP_PROXY=\"$http_proxy\" HTTPS_PROXY=\"$http_proxy\"; " + cmd)
            : cmd;
        int[] pair = PtyBridge.spawnPipe(lkernel, rootfs.getAbsolutePath(), "/bin/sh", full, new String[0], true);
        if (pair == null || pair.length < 2 || pair[0] < 0) throw new IOException("无法启动引导进程");
        int fd = pair[0], pid = pair[1];
        StringBuilder tail = new StringBuilder();
        byte[] buf = new byte[4096];
        try {
            int n;
            while ((n = PtyBridge.readFd(fd, buf)) > 0) {
                tail.append(new String(buf, 0, n, StandardCharsets.UTF_8));
                if (tail.length() > 1536) tail.delete(0, tail.length() - 768);
            }
        } finally {
            PtyBridge.closeFd(fd);
        }
        int rc = PtyBridge.waitPid(pid);
        if (rc != 0) throw new IOException("bootstrap exit " + rc + ": " + tail.toString().trim());
    }

    private static boolean isSymlink(File f) {
        try {
            return OsConstants.S_ISLNK(Os.lstat(f.getPath()).st_mode);
        } catch (Throwable e) {
            return false;
        }
    }

    private static void writeTextIfChanged(File f, String content) throws IOException {
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        if (f.isFile() && f.length() == bytes.length) {
            byte[] cur = Files.readAllBytes(f.toPath());
            if (java.util.Arrays.equals(cur, bytes)) return;
        }
        try (FileOutputStream fos = new FileOutputStream(f)) {
            fos.write(bytes);
        }
    }
}
