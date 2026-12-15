package today.honkai.lgd;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.system.Os;
import android.system.OsConstants;
import java.io.*;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

final class Distro {
    static final String PREFS = "lgd_prefs";
    static final String KEY_MIRROR = "mirror";
    static final String KEY_PROXY = "proxy";
    static final String KEY_BINDS = "binds";
    static final String KEY_VK_ICD = "vk_icd";
    static final String KEY_ZINK = "zink";
    static final String KEY_THEME = "theme";
    static final String KEY_COMPAT_GLYCIN = "compat_glycin";
    static final String KEY_COMPAT_SANDBOX = "compat_sandbox";

    static final String THEME_SYSTEM = "system";
    static final String THEME_LIGHT = "light";
    static final String THEME_DARK = "dark";

    static final String DEFAULT_VK_ICD = "/opt/turnip/freedreno_icd.aarch64.json";
    static final String ZINK_SHIM_GUEST = "/run/user/0/libzinkkopper.so";
    static final String MIRROR_TUNA = "tuna";
    static final String MIRROR_BFSU = "bfsu";
    static final String MIRROR_OFFICIAL = "official";

    final String id;
    final String label;
    final String shell;
    final String sizeHint;
    final boolean builtin;

    Distro(String id, String label, String shell, String sizeHint, boolean builtin) {
        this.id = id;
        this.label = label;
        this.shell = shell;
        this.sizeHint = sizeHint;
        this.builtin = builtin;
    }

    static SharedPreferences prefs(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    static String getMirror(Context ctx) { return prefs(ctx).getString(KEY_MIRROR, MIRROR_TUNA); }
    static String getProxy(Context ctx) { return prefs(ctx).getString(KEY_PROXY, "").trim(); }
    static String getVkIcd(Context ctx) { return prefs(ctx).getString(KEY_VK_ICD, "").trim(); }
    static boolean isZinkEnabled(Context ctx) { return prefs(ctx).getBoolean(KEY_ZINK, true); }
    static String getTheme(Context ctx) { return prefs(ctx).getString(KEY_THEME, THEME_SYSTEM); }
    static boolean isCompatGlycin(Context ctx) { return prefs(ctx).getBoolean(KEY_COMPAT_GLYCIN, true); }
    static boolean isCompatSandbox(Context ctx) { return prefs(ctx).getBoolean(KEY_COMPAT_SANDBOX, true); }

    static void setMirror(Context ctx, String v) { prefs(ctx).edit().putString(KEY_MIRROR, v).apply(); }
    static void setProxy(Context ctx, String v) { prefs(ctx).edit().putString(KEY_PROXY, v != null ? v.trim() : "").apply(); }
    static void setBindsRaw(Context ctx, String v) { prefs(ctx).edit().putString(KEY_BINDS, v != null ? v : "").apply(); }
    static void setVkIcd(Context ctx, String v) { prefs(ctx).edit().putString(KEY_VK_ICD, v != null ? v.trim() : "").apply(); }
    static void setZinkEnabled(Context ctx, boolean v) { prefs(ctx).edit().putBoolean(KEY_ZINK, v).apply(); }
    static void setTheme(Context ctx, String v) { prefs(ctx).edit().putString(KEY_THEME, v).apply(); }
    static void setCompatGlycin(Context ctx, boolean v) { prefs(ctx).edit().putBoolean(KEY_COMPAT_GLYCIN, v).apply(); }
    static void setCompatSandbox(Context ctx, boolean v) { prefs(ctx).edit().putBoolean(KEY_COMPAT_SANDBOX, v).apply(); }

    static String defaultBinds() {
        return Environment.getExternalStorageDirectory().getAbsolutePath() + ":/mnt/sdcard";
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

    static String mirrorLabel(String m) {
        if (MIRROR_BFSU.equals(m)) return "BFSU (CN)";
        if (MIRROR_OFFICIAL.equals(m)) return "Official";
        return "TUNA (CN)";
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

    static List<Distro> availableForDevice() {
        String abi = deviceAbi();
        List<Distro> list = new ArrayList<>();
        if ("arm64-v8a".equals(abi)) {
            list.add(new Distro("archarm", "Arch Linux ARM", "/bin/bash", "~830 MB", true));
            list.add(new Distro("ubuntu", "Ubuntu 24.04", "/bin/bash", "~30 MB", true));
            list.add(new Distro("alpine", "Alpine Linux 3.21", "/bin/sh", "~3.8 MB", true));
            list.add(new Distro("nix", "Nix (Alpine + Nix)", "/bin/bash", "~25 MB", true));
        } else if ("x86_64".equals(abi)) {
            list.add(new Distro("ubuntu", "Ubuntu 24.04", "/bin/bash", "~30 MB", true));
            list.add(new Distro("alpine", "Alpine Linux 3.21", "/bin/sh", "~3.5 MB", true));
            list.add(new Distro("nix", "Nix (Alpine + Nix)", "/bin/bash", "~25 MB", true));
        }
        return list;
    }

    static List<Distro> allImages(Context ctx) {
        List<Distro> list = availableForDevice();
        File dir = imagesDir(ctx);
        File[] files = dir.isDirectory() ? dir.listFiles() : null;
        if (files != null) {
            for (File f : files) {
                if (!f.isFile() || !f.getName().endsWith(".tar.gz")) continue;
                String base = f.getName().substring(0, f.getName().length() - 7);
                if (findTemplate(base) != null) continue;
                list.add(new Distro(base, base, "/bin/sh", InstanceStore.formatBytes(f.length()), false));
            }
        }
        return list;
    }

    static Distro findTemplate(String id) {
        for (Distro d : availableForDevice()) {
            if (d.id.equals(id)) return d;
        }
        return null;
    }

    static File imagesDir(Context ctx) {
        return new File(ctx.getApplicationContext().getFilesDir(), "images");
    }

    static File cachedTar(Context ctx, String imageId) {
        /* Alpine and Nix share the exact same Alpine minirootfs tarball */
        String key = "nix".equals(imageId) ? "alpine" : imageId;
        return new File(imagesDir(ctx), key + ".tar.gz");
    }

    static boolean isCached(Context ctx, String imageId) {
        File f = cachedTar(ctx, imageId);
        return f.isFile() && f.length() > 1024;
    }

    static void deleteCached(Context ctx, String imageId) {
        cachedTar(ctx, imageId).delete();
    }

    String downloadUrl(Context ctx, String customUrl) {
        if (customUrl != null && !customUrl.trim().isEmpty()) return customUrl.trim();
        String abi = deviceAbi();
        String m = getMirror(ctx);
        String mirrorHost = MIRROR_BFSU.equals(m)
            ? "https://mirrors.bfsu.edu.cn" : "https://mirrors.tuna.tsinghua.edu.cn";
        boolean official = MIRROR_OFFICIAL.equals(m);

        if ("alpine".equals(id) || "nix".equals(id)) {
            String arch = "arm64-v8a".equals(abi) ? "aarch64" : "x86_64";
            String base = official ? "https://dl-cdn.alpinelinux.org/alpine" : (mirrorHost + "/alpine");
            return base + "/v3.21/releases/" + arch + "/alpine-minirootfs-3.21.3-" + arch + ".tar.gz";
        }
        if ("ubuntu".equals(id)) {
            String arch = "arm64-v8a".equals(abi) ? "arm64" : "amd64";
            String base = official ? "https://cdimage.ubuntu.com/ubuntu-base" : (mirrorHost + "/ubuntu-cdimage/ubuntu-base");
            return base + "/releases/24.04/release/ubuntu-base-24.04.5-base-" + arch + ".tar.gz";
        }
        if ("archarm".equals(id)) {
            String base = official ? "http://os.archlinuxarm.org" : (mirrorHost + "/archlinuxarm");
            return base + "/os/ArchLinuxARM-aarch64-latest.tar.gz";
        }
        throw new IllegalStateException("该自定义镜像无内置下载地址");
    }

    interface InstallListener {
        void onStage(String text, int percent);
    }

    static File ensureImageTar(Context ctx, Distro image, String customUrl,
                               boolean forceDownload, InstallListener listener) throws IOException {
        File dest = cachedTar(ctx, image.id);
        if (!forceDownload && dest.isFile() && dest.length() > 1024 && (customUrl == null || customUrl.isEmpty())) {
            return dest;
        }
        imagesDir(ctx).mkdirs();
        File part = new File(imagesDir(ctx), dest.getName() + ".part");
        String url = image.downloadUrl(ctx, customUrl);
        Proxy proxy = parseProxy(getProxy(ctx));
        listener.onStage("正在下载 " + image.label + " [" + mirrorLabel(getMirror(ctx)) + "]...", 0);
        try {
            downloadWithRedirects(url, part, proxy, (done, total) -> {
                int pct = total > 0 ? (int) ((done * 58L) / total) : 0;
                String msg = total > 0
                    ? String.format(Locale.US, "下载中 %.1f / %.1f MB", done / 1048576.0, total / 1048576.0)
                    : String.format(Locale.US, "下载中 %.1f MB", done / 1048576.0);
                listener.onStage(msg, Math.min(58, pct));
            });
            dest.delete();
            if (!part.renameTo(dest)) {
                throw new IOException("无法保存镜像缓存: " + dest.getName());
            }
            return dest;
        } catch (IOException e) {
            part.delete();
            throw e;
        }
    }

    static File importImageUri(Context ctx, Uri uri, String imageId, InstallListener listener) throws IOException {
        imagesDir(ctx).mkdirs();
        String safe = InstanceStore.sanitizeId(imageId);
        if (safe.isEmpty()) safe = "custom-" + (System.currentTimeMillis() % 10000);
        if (findTemplate(safe) != null) safe = "custom-" + safe;
        File dest = new File(imagesDir(ctx), safe + ".tar.gz");
        File part = new File(imagesDir(ctx), safe + ".tar.gz.part");
        listener.onStage("正在导入 " + safe + ".tar.gz...", 5);
        try (InputStream in = ctx.getContentResolver().openInputStream(uri);
             OutputStream out = new BufferedOutputStream(new FileOutputStream(part), 65536)) {
            if (in == null) throw new IOException("无法读取所选文件");
            byte[] buf = new byte[65536];
            long done = 0;
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                done += n;
                if ((done & 0x3ffff) == 0) {
                    listener.onStage(String.format(Locale.US, "已复制 %.1f MB...", done / 1048576.0), 50);
                }
            }
        } catch (IOException e) {
            part.delete();
            throw e;
        }
        dest.delete();
        if (!part.renameTo(dest)) throw new IOException("无法重命名导入镜像");
        listener.onStage("导入完成", 100);
        return dest;
    }

    static Instance createInstance(Context ctx, Distro image, String customName, String customUrl,
                                   InstallListener listener) throws IOException {
        File tar = ensureImageTar(ctx, image, customUrl, false, listener);
        String name = (customName != null && !customName.trim().isEmpty()) ? customName.trim() : image.label;
        String id = InstanceStore.uniqueId(ctx, name);
        File rootfs = new File(InstanceStore.instancesRoot(ctx), id);
        if (rootfs.exists()) deleteRecursive(rootfs);
        rootfs.mkdirs();

        Instance inst = new Instance();
        inst.id = id;
        inst.name = name;
        inst.distroId = image.builtin ? image.id : "custom";
        inst.imageId = image.id;
        inst.rootfsPath = rootfs.getAbsolutePath();
        inst.shell = image.shell;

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
        Distro img = findTemplate(inst.imageId);
        if (img == null) img = findTemplate(inst.distroId);
        if (img == null) {
            img = new Distro(inst.imageId, inst.imageId, inst.shell, "", false);
        }
        File tar = ensureImageTar(ctx, img, "", false, listener);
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
            int pct = total > 0 ? 62 + (int) ((done * 32L) / total) : 78;
            listener.onStage("解压中 (" + files + " 个文件)...", Math.min(94, pct));
        });
        try { Os.chmod(rootfs.getPath(), 0755); } catch (Throwable ignored) {}

        listener.onStage("正在写入基础配置...", 95);
        new File(rootfs, "dev/shm").mkdirs();
        new File(rootfs, "tmp").mkdirs();
        new File(rootfs, "root").mkdirs();
        inst.shell = InstanceStore.detectShell(rootfs, inst.shell);
        syncRuntimeConfig(ctx, inst);

        if ("nix".equals(inst.distroId)) {
            new File(rootfs, "nix/store").mkdirs();
            new File(rootfs, "nix/var/nix").mkdirs();
            listener.onStage("正在通过 apk 安装 Nix...", 96);
            runGuestCmd(ctx, rootfs, inst.effectiveProxy(ctx),
                "apk update && apk add --no-cache nix ca-certificates bash git coreutils xz tar && update-ca-certificates");
            inst.shell = InstanceStore.detectShell(rootfs, "/bin/bash");
            syncRuntimeConfig(ctx, inst);
        }
    }

    static void syncRuntimeConfig(Context ctx, Instance inst) {
        File rootfs = inst.rootfsDir();
        if (!rootfs.isDirectory()) return;
        syncResolvConf(ctx, rootfs);
        syncGuestBaseFiles(inst.distroId, rootfs);
        syncPackageMirrors(ctx, inst.distroId, rootfs);
        syncGuestProxy(inst.effectiveProxy(ctx), rootfs);
        syncGuestGpu(inst.effectiveVkIcd(ctx), inst.effectiveZink(ctx), rootfs);
        syncGuestCompat(inst.effectiveCompatGlycin(ctx), rootfs);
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

    private static void syncGuestBaseFiles(String distroId, File rootfs) {
        try {
            File etc = new File(rootfs, "etc");
            etc.mkdirs();
            File mid = new File(etc, "machine-id");
            String curMid = mid.isFile() ? new String(Files.readAllBytes(mid.toPath()), StandardCharsets.UTF_8).trim() : "";
            if (curMid.length() != 32) {
                writeText(mid, UUID.randomUUID().toString().replace("-", "") + "\n");
                try { Os.chmod(mid.getPath(), 0644); } catch (Throwable ignored) {}
            }
            if ("archarm".equals(distroId)) {
                File lc = new File(etc, "locale.conf");
                String curLc = lc.isFile() ? new String(Files.readAllBytes(lc.toPath()), StandardCharsets.UTF_8).trim() : "";
                if (curLc.isEmpty() || "LANG=C".equals(curLc)) {
                    writeText(lc, "LANG=C.UTF-8\n");
                    try { Os.chmod(lc.getPath(), 0644); } catch (Throwable ignored) {}
                }
            }
        } catch (Throwable ignored) {}
    }

    private static void syncGuestCompat(boolean disableGlycinSandbox, File rootfs) {
        try {
            File profDir = new File(rootfs, "etc/profile.d");
            profDir.mkdirs();
            File pf = new File(profDir, "lgd-compat.sh");
            if (disableGlycinSandbox) {
                /* Unrooted Android SELinux blocks /proc/sys/kernel/overflowuid, breaking glycin's bwrap probe fallback */
                writeText(pf, "export GLYCIN_DISABLE_SANDBOX=i-know-the-risks\n");
            } else {
                pf.delete();
            }
            /* Only activates when PortalBridge placed /run/user/0/bin/xdg-open for an instance with dbus-daemon. */
            writeText(new File(profDir, "lgd-portal.sh"),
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

    static void syncPackageMirrors(Context ctx, String distroId, File rootfs) {
        String m = getMirror(ctx);
        boolean official = MIRROR_OFFICIAL.equals(m);
        String host = MIRROR_BFSU.equals(m) ? "https://mirrors.bfsu.edu.cn" : "https://mirrors.tuna.tsinghua.edu.cn";
        try {
            if ("alpine".equals(distroId) || "nix".equals(distroId)) {
                String base = official ? "https://dl-cdn.alpinelinux.org/alpine" : (host + "/alpine");
                File repo = new File(rootfs, "etc/apk/repositories");
                if (repo.getParentFile() != null) repo.getParentFile().mkdirs();
                writeText(repo, base + "/v3.21/main\n" + base + "/v3.21/community\n");
            }
            if ("nix".equals(distroId)) {
                String sub = official ? "https://cache.nixos.org"
                    : (host + "/nix-channels/store https://cache.nixos.org");
                File nixDir = new File(rootfs, "etc/nix");
                nixDir.mkdirs();
                writeText(new File(nixDir, "nix.conf"),
                    "experimental-features = nix-command flakes\n" +
                    "sandbox = false\n" +
                    "filter-syscalls = false\n" +
                    "build-users-group =\n" +
                    "auto-optimise-store = false\n" +
                    "connect-timeout = 5\n" +
                    "substituters = " + sub + "\n" +
                    "trusted-public-keys = cache.nixos.org-1:6NCHdD59X431o0gWypbMrAURkbJ16ZPMQFGspcDShjY=\n");
                File profDir = new File(rootfs, "etc/profile.d");
                profDir.mkdirs();
                new File(profDir, "zz-archdroid-nix.sh").delete();
                writeText(new File(profDir, "zz-lgd-nix.sh"),
                    "export NIX_REMOTE=\n" +
                    "export SSL_CERT_FILE=/etc/ssl/certs/ca-certificates.crt\n" +
                    "export NIX_SSL_CERT_FILE=/etc/ssl/certs/ca-certificates.crt\n" +
                    "export GC_NPROCS=\"${GC_NPROCS:-$(nproc 2>/dev/null || echo 1)}\"\n" +
                    "export PATH=\"/root/.nix-profile/bin:/nix/var/nix/profiles/default/bin:$PATH\"\n");
                File bashrc = new File(rootfs, "root/.bashrc");
                if (!bashrc.exists()) {
                    writeText(bashrc, "[ -f /etc/profile ] && . /etc/profile\nexport PS1='[nix:\\w]# '\n");
                }
            } else if ("archarm".equals(distroId)) {
                File ml = new File(rootfs, "etc/pacman.d/mirrorlist");
                if (ml.getParentFile() != null) ml.getParentFile().mkdirs();
                if (official) {
                    writeText(ml, "Server = http://mirror.archlinuxarm.org/$arch/$repo\n");
                } else {
                    writeText(ml, "Server = " + host + "/archlinuxarm/$arch/$repo\n"
                        + "Server = http://mirror.archlinuxarm.org/$arch/$repo\n");
                }
                patchPacmanConf(new File(rootfs, "etc/pacman.conf"));
            } else if ("ubuntu".equals(distroId)) {
                boolean arm = "arm64-v8a".equals(deviceAbi());
                String uri = official
                    ? (arm ? "http://ports.ubuntu.com/ubuntu-ports" : "http://archive.ubuntu.com/ubuntu")
                    : (arm ? (host + "/ubuntu-ports") : (host + "/ubuntu"));
                File deb822 = new File(rootfs, "etc/apt/sources.list.d/ubuntu.sources");
                if (deb822.getParentFile() != null) deb822.getParentFile().mkdirs();
                String aptUri = uri.replace("https://", "http://");
                writeText(deb822,
                    "Types: deb\n" +
                    "URIs: " + aptUri + "\n" +
                    "Suites: noble noble-updates noble-security\n" +
                    "Components: main universe restricted multiverse\n" +
                    "Signed-By: /usr/share/keyrings/ubuntu-archive-keyring.gpg\n");
                File aptConf = new File(rootfs, "etc/apt/apt.conf.d/99lgd");
                if (aptConf.getParentFile() != null) aptConf.getParentFile().mkdirs();
                writeText(aptConf, "APT::Sandbox::User \"root\";\n");
            }
        } catch (Throwable ignored) {}
    }

    private static void syncGuestProxy(String p, File rootfs) {
        File profDir = new File(rootfs, "etc/profile.d");
        profDir.mkdirs();
        new File(profDir, "archdroid-proxy.sh").delete();
        File pf = new File(profDir, "lgd-proxy.sh");
        try {
            if (p == null || p.isEmpty()) {
                pf.delete();
            } else {
                String url = DesktopLogic.shQuote(p.contains("://") ? p : ("http://" + p));
                writeText(pf,
                    "export http_proxy=" + url + "\n" +
                    "export https_proxy=" + url + "\n" +
                    "export HTTP_PROXY=" + url + "\n" +
                    "export HTTPS_PROXY=" + url + "\n" +
                    "export NO_PROXY='127.0.0.1,localhost'\n");
            }
        } catch (Throwable ignored) {}
    }

    private static void syncGuestGpu(String icd, boolean zink, File rootfs) {
        File profDir = new File(rootfs, "etc/profile.d");
        profDir.mkdirs();
        new File(profDir, "archdroid-gpu.sh").delete();
        File pf = new File(profDir, "lgd-gpu.sh");
        try {
            if (icd == null || icd.isEmpty()) {
                pf.delete();
                return;
            }
            String q = DesktopLogic.shQuote(icd);
            StringBuilder sb = new StringBuilder();
            sb.append("export VK_DRIVER_FILES=").append(q).append('\n');
            if (zink) {
                sb.append("export MESA_LOADER_DRIVER_OVERRIDE=zink\n");
                sb.append("export GALLIUM_DRIVER=zink\n");
                sb.append("if [ -r ").append(ZINK_SHIM_GUEST)
                    .append(" ] && { [ -e /lib/ld-linux-aarch64.so.1 ] || [ -e /lib64/ld-linux-x86-64.so.2 ]; }; then\n")
                    .append("  case \":${LD_PRELOAD:-}:\" in\n")
                    .append("    *:").append(ZINK_SHIM_GUEST).append(":*) ;;\n")
                    .append("    *) export LD_PRELOAD=\"").append(ZINK_SHIM_GUEST).append("${LD_PRELOAD:+:$LD_PRELOAD}\" ;;\n")
                    .append("  esac\n")
                    .append("fi\n");
            }
            writeText(pf, sb.toString());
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
            try { Os.remove(rc.getPath()); } catch (Throwable ignored) {}
            writeText(rc, sb.toString());
        } catch (Throwable ignored) {}
    }

    static Proxy parseProxy(String spec) {
        if (spec == null || spec.trim().isEmpty()) return Proxy.NO_PROXY;
        String s = spec.trim();
        if (s.startsWith("http://")) s = s.substring(7);
        else if (s.startsWith("https://")) s = s.substring(8);
        int slash = s.indexOf('/');
        if (slash >= 0) s = s.substring(0, slash);
        int colon = s.lastIndexOf(':');
        if (colon <= 0 || colon >= s.length() - 1) return Proxy.NO_PROXY;
        try {
            return new Proxy(Proxy.Type.HTTP,
                new InetSocketAddress(s.substring(0, colon), Integer.parseInt(s.substring(colon + 1))));
        } catch (Throwable e) {
            return Proxy.NO_PROXY;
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

    private static void downloadWithRedirects(String urlStr, File dest, Proxy proxy, DlProgress cb) throws IOException {
        String cur = urlStr;
        for (int hops = 0; hops < 8; hops++) {
            HttpURLConnection conn = (HttpURLConnection) new URL(cur).openConnection(proxy);
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(30000);
            conn.setInstanceFollowRedirects(false);
            conn.setRequestProperty("User-Agent", "LGD/0.2");
            int code = conn.getResponseCode();
            if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                String loc = conn.getHeaderField("Location");
                conn.disconnect();
                if (loc == null) throw new IOException("Redirect without Location");
                cur = new URL(new URL(cur), loc).toString();
                continue;
            }
            if (code != 200) {
                conn.disconnect();
                throw new IOException("HTTP " + code + " for " + cur);
            }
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
                        lastCb = done;
                        cb.onBytes(done, total);
                    }
                }
                cb.onBytes(done, total);
            } finally {
                conn.disconnect();
            }
            return;
        }
        throw new IOException("Too many redirects");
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

    private static void patchPacmanConf(File conf) {
        if (!conf.isFile()) return;
        try {
            String text = new String(Files.readAllBytes(conf.toPath()), StandardCharsets.UTF_8);
            StringBuilder out = new StringBuilder(text.length() + 32);
            boolean hasDisableSandbox = false, changed = false;
            for (String line : text.split("\n", -1)) {
                String t = line.trim();
                if (t.equals("DisableSandbox")) hasDisableSandbox = true;
                if (t.startsWith("DownloadUser") || t.equals("CheckSpace")) {
                    out.append('#').append(line).append('\n');
                    changed = true;
                } else {
                    out.append(line).append('\n');
                }
            }
            if (!text.endsWith("\n") && out.length() > 0) out.setLength(out.length() - 1);
            String res = out.toString();
            if (!hasDisableSandbox) {
                res = res.replaceFirst("(?m)^\\[options\\]$", "[options]\nDisableSandbox");
                changed = true;
            }
            if (changed) writeText(conf, res);
        } catch (Throwable ignored) {}
    }

    private static void writeText(File f, String content) throws IOException {
        try (FileOutputStream fos = new FileOutputStream(f)) {
            fos.write(content.getBytes(StandardCharsets.UTF_8));
        }
    }
}
