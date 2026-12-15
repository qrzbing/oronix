package dev.archdroid;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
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
import java.util.ArrayList;
import java.util.List;

final class Distro {
    static final String PREFS = "archdroid_prefs";
    static final String KEY_MIRROR = "mirror";
    static final String KEY_PROXY = "proxy";
    static final String KEY_BINDS = "binds";
    static final String KEY_VK_ICD = "vk_icd";
    static final String KEY_ZINK = "zink";
    static final String DEFAULT_VK_ICD = "/opt/turnip/freedreno_icd.aarch64.json";
    static final String ZINK_SHIM_GUEST = "/run/user/0/libzinkkopper.so";
    static final String MIRROR_TUNA = "tuna";
    static final String MIRROR_BFSU = "bfsu";
    static final String MIRROR_OFFICIAL = "official";

    final String id;
    final String label;
    final String shell;
    final String sizeHint;

    Distro(String id, String label, String shell, String sizeHint) {
        this.id = id;
        this.label = label;
        this.shell = shell;
        this.sizeHint = sizeHint;
    }

    @Override
    public String toString() {
        return label + " (" + sizeHint + ")";
    }

    static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    static String getMirror(Context ctx) {
        return prefs(ctx).getString(KEY_MIRROR, MIRROR_TUNA);
    }

    static String getProxy(Context ctx) {
        return prefs(ctx).getString(KEY_PROXY, "").trim();
    }

    static String defaultBinds() {
        return Environment.getExternalStorageDirectory().getAbsolutePath() + ":/mnt/sdcard";
    }

    static String getBindsRaw(Context ctx) {
        SharedPreferences sp = prefs(ctx);
        if (!sp.contains(KEY_BINDS)) return defaultBinds();
        return sp.getString(KEY_BINDS, "");
    }

    static String[] getBinds(Context ctx) {
        String raw = getBindsRaw(ctx);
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

    static String getVkIcd(Context ctx) {
        return prefs(ctx).getString(KEY_VK_ICD, "").trim();
    }

    static boolean isZinkEnabled(Context ctx) {
        return prefs(ctx).getBoolean(KEY_ZINK, true);
    }

    static String resolveVkIcd(Context ctx, File rootfs) {
        String custom = getVkIcd(ctx);
        if (!custom.isEmpty()) return custom;
        if (rootfs != null && new File(rootfs, DEFAULT_VK_ICD.substring(1)).isFile()) {
            return DEFAULT_VK_ICD;
        }
        return "";
    }

    static void saveConfig(Context ctx, String mirror, String proxy, String binds,
                           String vkIcd, boolean zink) {
        prefs(ctx).edit()
            .putString(KEY_MIRROR, mirror)
            .putString(KEY_PROXY, proxy != null ? proxy.trim() : "")
            .putString(KEY_BINDS, binds != null ? binds : "")
            .putString(KEY_VK_ICD, vkIcd != null ? vkIcd.trim() : "")
            .putBoolean(KEY_ZINK, zink)
            .apply();
    }

    static String mirrorLabel(String m) {
        if (MIRROR_BFSU.equals(m)) return "BFSU (CN)";
        if (MIRROR_OFFICIAL.equals(m)) return "Official";
        return "TUNA (CN)";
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
            list.add(new Distro("alpine", "Alpine Linux 3.21", "/bin/sh", "~3.8 MB"));
            list.add(new Distro("ubuntu", "Ubuntu 24.04 Base", "/bin/bash", "~30 MB"));
            list.add(new Distro("archarm", "Arch Linux ARM", "/bin/bash", "~830 MB"));
            list.add(new Distro("nix", "Nix (Alpine + Nix)", "/bin/bash", "~25 MB"));
        } else if ("x86_64".equals(abi)) {
            list.add(new Distro("alpine", "Alpine Linux 3.21", "/bin/sh", "~3.5 MB"));
            list.add(new Distro("ubuntu", "Ubuntu 24.04 Base", "/bin/bash", "~30 MB"));
            list.add(new Distro("nix", "Nix (Alpine + Nix)", "/bin/bash", "~25 MB"));
        }
        return list;
    }

    String downloadUrl(Context ctx, String customUrl) {
        if (customUrl != null && !customUrl.trim().isEmpty()) return customUrl.trim();
        String abi = deviceAbi();
        String m = getMirror(ctx);
        String mirrorHost = MIRROR_BFSU.equals(m) ? "https://mirrors.bfsu.edu.cn" : "https://mirrors.tuna.tsinghua.edu.cn";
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
        throw new IllegalStateException("Unknown distro: " + id);
    }

    File rootfsDir(Context ctx) {
        return new File(new File(ctx.getFilesDir(), "distros"), id);
    }

    File readyMarker(Context ctx) {
        return new File(rootfsDir(ctx), ".archdroid_ready");
    }

    boolean isInstalled(Context ctx) {
        return readyMarker(ctx).isFile();
    }

    interface InstallListener {
        void onStage(String text, int percent);
    }

    void install(Context ctx, String customUrl, InstallListener listener) throws IOException {
        File cacheTar = new File(ctx.getCacheDir(), id + ".tar.gz.part");
        File rootfs = rootfsDir(ctx);
        String url = downloadUrl(ctx, customUrl);
        Proxy proxy = parseProxy(getProxy(ctx));

        listener.onStage("Downloading " + label + " [" + mirrorLabel(getMirror(ctx)) + "]...", 0);
        downloadWithRedirects(url, cacheTar, proxy, (done, total) -> {
            int pct = total > 0 ? (int) ((done * 60L) / total) : 0;
            String msg = total > 0
                ? String.format("Downloading %.1f / %.1f MB", done / 1048576.0, total / 1048576.0)
                : String.format("Downloading %.1f MB", done / 1048576.0);
            listener.onStage(msg, Math.min(60, pct));
        });

        listener.onStage("Cleaning old rootfs...", 61);
        deleteRecursive(rootfs);
        rootfs.mkdirs();

        listener.onStage("Extracting " + label + "...", 62);
        TarGzExtractor.extract(cacheTar, rootfs, (done, total, files) -> {
            int pct = total > 0 ? 62 + (int) ((done * 36L) / total) : 80;
            listener.onStage("Extracting (" + files + " files)...", Math.min(98, pct));
        });
        cacheTar.delete();

        listener.onStage("Configuring DNS, mirror & proxy...", 90);
        new File(rootfs, "dev/shm").mkdirs();
        new File(rootfs, "tmp").mkdirs();
        new File(rootfs, "root").mkdirs();
        syncRuntimeConfig(ctx, id, rootfs);

        if ("nix".equals(id)) {
            new File(rootfs, "nix/store").mkdirs();
            new File(rootfs, "nix/var/nix").mkdirs();
            listener.onStage("Installing Nix packages via apk...", 93);
            runGuestCmd(ctx, rootfs,
                "apk update && apk add --no-cache nix ca-certificates bash git coreutils xz tar && update-ca-certificates");
            syncRuntimeConfig(ctx, id, rootfs);
        }

        writeText(readyMarker(ctx), "ok\n");
        listener.onStage("Installed " + label, 100);
    }

    static void syncRuntimeConfig(Context ctx, String distroId, File rootfs) {
        syncResolvConf(ctx, rootfs);
        syncGuestBaseFiles(distroId, rootfs);
        syncPackageMirrors(ctx, distroId, rootfs);
        syncGuestProxy(ctx, rootfs);
        syncGuestGpu(ctx, rootfs);
        for (String spec : getBinds(ctx)) {
            String guest = spec.substring(spec.indexOf(':') + 1);
            if (guest.equals("/proc") || guest.startsWith("/proc/")
                || guest.equals("/sys") || guest.startsWith("/sys/")
                || guest.equals("/dev") || guest.startsWith("/dev/")) continue;
            File mp = new File(rootfs, guest.substring(1));
            if (!mp.exists()) mp.mkdirs();
        }
    }

    private static void syncGuestBaseFiles(String distroId, File rootfs) {
        try {
            File etc = new File(rootfs, "etc");
            etc.mkdirs();
            File mid = new File(etc, "machine-id");
            String curMid = mid.isFile() ? new String(java.nio.file.Files.readAllBytes(mid.toPath()), StandardCharsets.UTF_8).trim() : "";
            if (curMid.length() != 32) {
                writeText(mid, java.util.UUID.randomUUID().toString().replace("-", "") + "\n");
                try { Os.chmod(mid.getPath(), 0644); } catch (Throwable ignored) {}
            }
            if ("archarm".equals(distroId)) {
                File lc = new File(etc, "locale.conf");
                String curLc = lc.isFile() ? new String(java.nio.file.Files.readAllBytes(lc.toPath()), StandardCharsets.UTF_8).trim() : "";
                if (curLc.isEmpty() || "LANG=C".equals(curLc)) {
                    writeText(lc, "LANG=C.UTF-8\n");
                    try { Os.chmod(lc.getPath(), 0644); } catch (Throwable ignored) {}
                }
            }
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
                String sub = official
                    ? "https://cache.nixos.org"
                    : (host + "/nix-channels/store https://cache.nixos.org");
                File nixDir = new File(rootfs, "etc/nix");
                nixDir.mkdirs();
                /* Unrooted single-user Nix: disable namespaces, seccomp filter-syscalls, and hardlink optimise */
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
                writeText(new File(profDir, "zz-archdroid-nix.sh"),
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
                String uri;
                if (official) {
                    uri = arm ? "http://ports.ubuntu.com/ubuntu-ports" : "http://archive.ubuntu.com/ubuntu";
                } else {
                    uri = arm ? (host + "/ubuntu-ports") : (host + "/ubuntu");
                }
                File deb822 = new File(rootfs, "etc/apt/sources.list.d/ubuntu.sources");
                if (deb822.getParentFile() != null) deb822.getParentFile().mkdirs();
                /* Ubuntu 24.04 base ships without ca-certificates initially, so use http:// for apt bootstrap */
                String aptUri = uri.replace("https://", "http://");
                writeText(deb822,
                    "Types: deb\n" +
                    "URIs: " + aptUri + "\n" +
                    "Suites: noble noble-updates noble-security\n" +
                    "Components: main universe restricted multiverse\n" +
                    "Signed-By: /usr/share/keyrings/ubuntu-archive-keyring.gpg\n");
                /* Disable apt sandbox user drop (_apt) since unrooted fake-root cannot setgroups/setuid cleanly */
                File aptConf = new File(rootfs, "etc/apt/apt.conf.d/99archdroid");
                if (aptConf.getParentFile() != null) aptConf.getParentFile().mkdirs();
                writeText(aptConf, "APT::Sandbox::User \"root\";\n");
            }
        } catch (Throwable ignored) {}
    }

    static void syncGuestProxy(Context ctx, File rootfs) {
        String p = getProxy(ctx);
        File profDir = new File(rootfs, "etc/profile.d");
        profDir.mkdirs();
        File pf = new File(profDir, "archdroid-proxy.sh");
        try {
            if (p.isEmpty()) {
                pf.delete();
            } else {
                String url = p.contains("://") ? p : ("http://" + p);
                writeText(pf,
                    "export http_proxy=\"" + url + "\"\n" +
                    "export https_proxy=\"" + url + "\"\n" +
                    "export HTTP_PROXY=\"" + url + "\"\n" +
                    "export HTTPS_PROXY=\"" + url + "\"\n" +
                    "export NO_PROXY=\"127.0.0.1,localhost\"\n");
            }
        } catch (Throwable ignored) {}
    }

    static void syncGuestGpu(Context ctx, File rootfs) {
        File profDir = new File(rootfs, "etc/profile.d");
        profDir.mkdirs();
        File pf = new File(profDir, "archdroid-gpu.sh");
        String icd = resolveVkIcd(ctx, rootfs);
        try {
            if (icd.isEmpty()) {
                pf.delete();
                return;
            }
            String q = "'" + icd.replace("'", "'\\''") + "'";
            StringBuilder sb = new StringBuilder();
            sb.append("export VK_DRIVER_FILES=").append(q).append('\n');
            if (isZinkEnabled(ctx)) {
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

    static void syncResolvConf(Context ctx, File rootfs) {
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
        if (sb.length() == 0) {
            sb.append("nameserver 223.5.5.5\nnameserver 8.8.8.8\n");
        }
        try {
            File etc = new File(rootfs, "etc");
            etc.mkdirs();
            File rc = new File(etc, "resolv.conf");
            /* Arch ships /etc/resolv.conf as a dangling symlink to /run/systemd/resolve/resolv.conf */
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
            String host = s.substring(0, colon);
            int port = Integer.parseInt(s.substring(colon + 1));
            return new Proxy(Proxy.Type.HTTP, new InetSocketAddress(host, port));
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
            conn.setRequestProperty("User-Agent", "ArchDroid/0.1");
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
                long done = 0;
                long lastCb = 0;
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

    private static void runGuestCmd(Context ctx, File rootfs, String cmd) throws IOException {
        String lkernel = ctx.getApplicationInfo().nativeLibraryDir + "/liblkernel.so";
        ProcessBuilder pb = new ProcessBuilder(lkernel, rootfs.getAbsolutePath(), "/bin/sh", "-c", cmd);
        pb.redirectErrorStream(true);
        String p = getProxy(ctx);
        if (!p.isEmpty()) {
            String url = p.contains("://") ? p : ("http://" + p);
            pb.environment().put("http_proxy", url);
            pb.environment().put("https_proxy", url);
            pb.environment().put("HTTP_PROXY", url);
            pb.environment().put("HTTPS_PROXY", url);
        }
        Process proc = pb.start();
        StringBuilder tail = new StringBuilder();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                if (tail.length() > 1024) tail.delete(0, tail.length() - 512);
                tail.append(line).append('\n');
            }
        }
        try {
            int rc = proc.waitFor();
            if (rc != 0) throw new IOException("bootstrap exit " + rc + ": " + tail.toString().trim());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            proc.destroyForcibly();
            throw new IOException("bootstrap interrupted");
        }
    }

    private static void patchPacmanConf(File conf) {
        if (!conf.isFile()) return;
        try {
            byte[] data = java.nio.file.Files.readAllBytes(conf.toPath());
            String text = new String(data, StandardCharsets.UTF_8);
            StringBuilder out = new StringBuilder(text.length() + 32);
            boolean hasDisableSandbox = false;
            boolean changed = false;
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
                /* Pacman 7 Landlock + alpm user-drop fail under unrooted Android fake-root */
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
