package dev.archdroid;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.os.Build;
import android.system.Os;
import android.system.OsConstants;
import java.io.*;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

final class Distro {
    final String id;
    final String label;
    final String url;
    final String shell;
    final String sizeHint;

    Distro(String id, String label, String url, String shell, String sizeHint) {
        this.id = id;
        this.label = label;
        this.url = url;
        this.shell = shell;
        this.sizeHint = sizeHint;
    }

    @Override
    public String toString() {
        return label + " (" + sizeHint + ")";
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
            list.add(new Distro(
                "alpine", "Alpine Linux 3.21",
                "https://dl-cdn.alpinelinux.org/alpine/v3.21/releases/aarch64/alpine-minirootfs-3.21.3-aarch64.tar.gz",
                "/bin/sh", "~3.8 MB"
            ));
            list.add(new Distro(
                "ubuntu", "Ubuntu 24.04 Base",
                "https://cdimage.ubuntu.com/ubuntu-base/releases/24.04/release/ubuntu-base-24.04.5-base-arm64.tar.gz",
                "/bin/bash", "~30 MB"
            ));
            list.add(new Distro(
                "archarm", "Arch Linux ARM",
                "https://mirrors.tuna.tsinghua.edu.cn/archlinuxarm/os/ArchLinuxARM-aarch64-latest.tar.gz",
                "/bin/bash", "~830 MB"
            ));
        } else if ("x86_64".equals(abi)) {
            list.add(new Distro(
                "alpine", "Alpine Linux 3.21",
                "https://dl-cdn.alpinelinux.org/alpine/v3.21/releases/x86_64/alpine-minirootfs-3.21.3-x86_64.tar.gz",
                "/bin/sh", "~3.5 MB"
            ));
            list.add(new Distro(
                "ubuntu", "Ubuntu 24.04 Base",
                "https://cdimage.ubuntu.com/ubuntu-base/releases/24.04/release/ubuntu-base-24.04.5-base-amd64.tar.gz",
                "/bin/bash", "~30 MB"
            ));
        }
        return list;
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

    void install(Context ctx, InstallListener listener) throws IOException {
        File cacheTar = new File(ctx.getCacheDir(), id + ".tar.gz.part");
        File rootfs = rootfsDir(ctx);

        listener.onStage("Downloading " + label + "...", 0);
        downloadWithRedirects(url, cacheTar, (done, total) -> {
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

        listener.onStage("Configuring DNS & environment...", 99);
        new File(rootfs, "dev/shm").mkdirs();
        new File(rootfs, "tmp").mkdirs();
        new File(rootfs, "root").mkdirs();
        syncResolvConf(ctx, rootfs);

        if ("archarm".equals(id)) {
            File ml = new File(rootfs, "etc/pacman.d/mirrorlist");
            if (ml.getParentFile() != null) ml.getParentFile().mkdirs();
            writeText(ml,
                "Server = https://mirrors.tuna.tsinghua.edu.cn/archlinuxarm/$arch/$repo\n" +
                "Server = http://mirror.archlinuxarm.org/$arch/$repo\n");
        }

        writeText(readyMarker(ctx), "ok\n");
        listener.onStage("Installed " + label, 100);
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
            writeText(new File(etc, "resolv.conf"), sb.toString());
        } catch (Throwable ignored) {}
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

    private static void downloadWithRedirects(String urlStr, File dest, DlProgress cb) throws IOException {
        String cur = urlStr;
        for (int hops = 0; hops < 8; hops++) {
            HttpURLConnection conn = (HttpURLConnection) new URL(cur).openConnection();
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

    private static void writeText(File f, String content) throws IOException {
        try (FileOutputStream fos = new FileOutputStream(f)) {
            fos.write(content.getBytes(StandardCharsets.UTF_8));
        }
    }
}
