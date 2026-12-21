package today.honkai.oronix;

import android.content.Context;
import android.content.Intent;
import android.content.pm.ShortcutInfo;
import android.content.pm.ShortcutManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.Icon;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.system.Os;
import android.system.OsConstants;
import android.util.Base64;
import android.util.LruCache;
import android.view.View;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Queue;
import java.util.function.Consumer;
import java.util.zip.GZIPInputStream;

final class AppCatalog {
    static final class LinuxApp {
        String key;
        String name;
        String execClean;
        String execBase;
        String iconName = "";
        String wmClass = "";
        String workDir = "";
        String categories = "";
        boolean terminal;
        boolean custom;
        boolean hiddenByDefault;
        int recipe;
        boolean recipeAutoDetected;
    }

    private static final String[] EXEC_SEARCH_DIRS = {
        "/root/.nix-profile/bin",
        Distro.RUNTIME_STATE + "/bin",
        "/nix/var/nix/profiles/default/bin",
        "/usr/local/bin",
        "/usr/bin",
        "/bin"
    };

    private static final String[] APP_DIRS = {
        "/root/.local/share/applications",
        "/root/.nix-profile/share/applications",
        "/nix/var/nix/profiles/default/share/applications",
        "/usr/local/share/applications",
        "/usr/share/applications"
    };

    private static final String[] ICON_ROOTS = {
        "/root/.local/share/icons",
        "/root/.nix-profile/share/icons",
        Distro.RUNTIME_STATE + "/share/icons",
        "/nix/var/nix/profiles/default/share/icons",
        "/usr/local/share/icons",
        "/usr/share/icons"
    };

    private static final String[] ICON_THEMES = { "hicolor", "Adwaita", "breeze", "Papirus" };
    private static final String[] PNG_SIZES_HI = { "256x256", "192x192", "128x128", "96x96", "512x512", "384x384", "64x64" };
    private static final String[] PNG_SIZES_LO = { "48x48", "32x32" };
    private static final String[] PIXMAP_DIRS = {
        "/root/.nix-profile/share/pixmaps",
        Distro.RUNTIME_STATE + "/share/pixmaps",
        "/nix/var/nix/profiles/default/share/pixmaps",
        "/usr/share/pixmaps"
    };

    private static final int[] MONOGRAM_COLORS = {
        0xFF2563EB, 0xFF0D9488, 0xFF7C3AED, 0xFFDB2777,
        0xFFD97706, 0xFF059669, 0xFF4F46E5, 0xFF0284C7
    };

    private static final LruCache<String, Bitmap> MEM_ICONS = new LruCache<>(128);
    private static final Map<String, List<LinuxApp>> SCAN_CACHE = new HashMap<>();

    private static volatile File sharedNixDir;

    static void setSharedNixDir(File dir) {
        sharedNixDir = dir;
    }

    private static File mapGuestPath(File rootfs, File nixDir, String vp) {
        if ("/".equals(vp)) return rootfs;
        if (nixDir != null) {
            String sub = MirrorLogic.mapGuestNixSubpath(vp);
            if (sub != null) return sub.isEmpty() ? nixDir : new File(nixDir, sub);
        }
        return new File(rootfs, vp.substring(1));
    }

    static File resolveGuestPath(File rootfs, String vpath) {
        File nixDir = (rootfs != null && new File(rootfs, "nix/var/nix/db").isDirectory()) ? null : sharedNixDir;
        return resolveGuestPath(rootfs, nixDir, vpath);
    }

    private static String resolveVirtualGuestPath(File rootfs, File nixDir, String vpath) {
        if (rootfs == null || vpath == null || vpath.isEmpty()) return null;
        return DesktopLogic.resolveVirtualPath(vpath, vp -> {
            File f = mapGuestPath(rootfs, nixDir, vp);
            try {
                int mode = Os.lstat(f.getPath()).st_mode;
                if (OsConstants.S_ISLNK(mode)) return Os.readlink(f.getPath());
            } catch (Throwable ignored) {}
            return null;
        });
    }

    static File resolveGuestPath(File rootfs, File nixDir, String vpath) {
        String norm = resolveVirtualGuestPath(rootfs, nixDir, vpath);
        return norm == null ? null : mapGuestPath(rootfs, nixDir, norm);
    }

    private static boolean guestIsFile(File rootfs, File nixDir, String vpath) {
        File f = resolveGuestPath(rootfs, nixDir, vpath);
        return f != null && f.isFile();
    }

    private static String[] withUserDir(String[] base, String userDir) {
        if (userDir == null) return base;
        String[] out = new String[base.length + 1];
        out[0] = userDir;
        System.arraycopy(base, 0, out, 1, base.length);
        return out;
    }

    /* shortcut: skips makeBinaryWrapper ELF wrappers (still covered by ELECTRON_DISABLE_SANDBOX=1
     * and the per-app manual recipe override); add ELF inspection only if needed. */
    private static boolean isElectronExecutable(File rootfs, String home, String execClean) {
        String cmd = DesktopLogic.extractExecCmd(execClean);
        if (rootfs == null || cmd.isEmpty()) return false;
        File nixDir = new File(rootfs, "nix/var/nix/db").isDirectory() ? null : sharedNixDir;
        String vpath = null;
        if (cmd.startsWith("/")) {
            vpath = cmd;
        } else {
            String userBin = "/root".equals(home) ? null : (home + "/.local/bin");
            for (String dir : withUserDir(EXEC_SEARCH_DIRS, userBin)) {
                String cand = dir + "/" + cmd;
                if (guestIsFile(rootfs, nixDir, cand)) { vpath = cand; break; }
            }
        }
        if (vpath == null) return false;
        for (int hop = 0; hop < 4; hop++) {
            String norm = resolveVirtualGuestPath(rootfs, nixDir, vpath);
            if (norm == null) return false;
            File f = mapGuestPath(rootfs, nixDir, norm);
            if (f == null || !f.isFile()) return false;
            if (DesktopLogic.isElectronBinaryName(f.getName())) return true;
            long len = f.length();
            if (len >= 2 && len <= 64 * 1024) {
                try {
                    byte[] raw = Files.readAllBytes(f.toPath());
                    if (raw.length >= 2 && raw[0] == '#' && raw[1] == '!') {
                        String text = new String(raw, StandardCharsets.UTF_8);
                        if (DesktopLogic.hasElectronWrapperHint(text)) return true;
                        String next = DesktopLogic.extractWrapperExecTarget(text);
                        if (next.isEmpty() || next.equals(norm)) return false;
                        vpath = next;
                        continue;
                    }
                } catch (Throwable ignored) {
                    return false;
                }
            }
            int sl = norm.lastIndexOf('/');
            String dir = sl > 0 ? norm.substring(0, sl) : "";
            return guestIsFile(rootfs, nixDir, dir + "/icudtl.dat")
                && guestIsFile(rootfs, nixDir, dir + "/resources.pak")
                && guestIsFile(rootfs, nixDir, dir + "/chrome_100_percent.pak")
                && !guestIsFile(rootfs, nixDir, dir + "/libcef.so");
        }
        return false;
    }

    private static void applyDetectedRecipe(File rootfs, String home, LinuxApp app) {
        if (app.recipe == DesktopLogic.RECIPE_NONE && !app.terminal && isElectronExecutable(rootfs, home, app.execClean)) {
            app.recipe = DesktopLogic.RECIPE_ELECTRON;
            app.recipeAutoDetected = true;
        }
    }

    static List<LinuxApp> scan(Instance inst, boolean forceRefresh) {
        if (inst == null) return Collections.emptyList();
        synchronized (SCAN_CACHE) {
            if (!forceRefresh && SCAN_CACHE.containsKey(inst.id)) {
                return new ArrayList<>(SCAN_CACHE.get(inst.id));
            }
        }
        File rootfs = inst.rootfsDir();
        String home = inst.effectiveHome();
        Locale locale = I18n.currentLocale();
        Map<String, LinuxApp> found = new LinkedHashMap<>();

        if (rootfs.isDirectory()) {
            String userApps = "/root".equals(home) ? null : (home + "/.local/share/applications");
            for (String vdir : withUserDir(APP_DIRS, userApps)) {
                File dir = resolveGuestPath(rootfs, vdir);
                if (dir == null || !dir.isDirectory()) continue;
                File[] files = dir.listFiles();
                if (files == null) continue;
                for (File f : files) {
                    String fn = f.getName();
                    if (!fn.endsWith(".desktop") || found.containsKey(fn)) continue;
                    File target = resolveGuestPath(rootfs, vdir + "/" + fn);
                    if (target == null || !target.isFile() || target.length() > 256 * 1024) continue;
                    try {
                        String text = new String(Files.readAllBytes(target.toPath()), StandardCharsets.UTF_8);
                        DesktopLogic.ParsedEntry pe = DesktopLogic.parseDesktopEntry(text, locale);
                        if (pe == null) continue;
                        LinuxApp app = new LinuxApp();
                        app.key = fn;
                        app.name = pe.name;
                        app.execClean = pe.execClean;
                        app.execBase = pe.execBase;
                        app.iconName = pe.icon;
                        app.wmClass = pe.wmClass;
                        app.workDir = pe.workDir;
                        app.categories = pe.categories;
                        app.terminal = pe.terminal;
                        app.hiddenByDefault = pe.noDisplay || pe.hidden;
                        app.recipe = DesktopLogic.matchRecipe(pe.execBase, pe.wmClass, fn);
                        applyDetectedRecipe(rootfs, home, app);
                        found.put(fn, app);
                    } catch (Throwable ignored) {}
                }
            }
        }

        for (Instance.CustomApp ca : inst.customApps) {
            LinuxApp app = new LinuxApp();
            app.key = ca.key;
            app.name = ca.name;
            app.execClean = DesktopLogic.stripFieldCodes(ca.exec);
            app.execBase = DesktopLogic.extractExecBase(app.execClean);
            app.workDir = ca.workDir != null ? ca.workDir : "";
            app.terminal = ca.terminal;
            app.custom = true;
            app.recipe = DesktopLogic.matchRecipe(app.execBase, "", ca.key);
            applyDetectedRecipe(rootfs, home, app);
            found.put(ca.key, app);
        }

        List<LinuxApp> out = new ArrayList<>(found.values());
        out.sort(Comparator.comparing(a -> a.name.toLowerCase(I18n.currentLocale())));
        synchronized (SCAN_CACHE) {
            SCAN_CACHE.put(inst.id, new ArrayList<>(out));
        }
        return out;
    }

    static void invalidateAll() {
        invalidate(null);
    }

    static void invalidate(String instanceId) {
        synchronized (SCAN_CACHE) {
            if (instanceId == null) SCAN_CACHE.clear();
            else SCAN_CACHE.remove(instanceId);
        }
    }

    static boolean isCached(String instanceId) {
        if (instanceId == null) return false;
        synchronized (SCAN_CACHE) { return SCAN_CACHE.containsKey(instanceId); }
    }

    static LinuxApp findCachedApp(String instId, String appKey) {
        if (instId == null || instId.isEmpty() || appKey == null || appKey.isEmpty()) return null;
        synchronized (SCAN_CACHE) {
            List<LinuxApp> cached = SCAN_CACHE.get(instId);
            if (cached == null) return null;
            for (LinuxApp a : cached) {
                if (appKey.equals(a.key)) return a;
            }
        }
        return null;
    }

    static LinuxApp findApp(Instance inst, String appKey) {
        if (inst == null || appKey == null || appKey.isEmpty()) return null;
        for (LinuxApp a : scan(inst, false)) {
            if (appKey.equals(a.key)) return a;
        }
        for (LinuxApp a : scan(inst, true)) {
            if (appKey.equals(a.key)) return a;
        }
        return null;
    }

    static boolean isVisible(Instance inst, LinuxApp app) {
        Instance.AppOverride ov = inst.appOverrides.get(app.key);
        if (ov != null && ov.hidden) return false;
        return !app.hiddenByDefault;
    }

    static String buildLaunchScript(Context ctx, Instance inst, LinuxApp app) {
        Instance.AppOverride ov = inst.appOverrides.get(app.key);
        boolean glycin = inst.effectiveAppGlycin(ctx, app.key);
        boolean sandbox = inst.effectiveAppSandbox(ctx, app.key);
        String extraArgs = ov != null ? ov.extraArgs : "";
        String extraEnv = ov != null ? ov.extraEnv : "";
        return DesktopLogic.buildLaunchScript(
            app.execClean, app.execBase, app.wmClass, app.key, inst.effectiveAppRecipe(app.key, app.recipe),
            app.workDir, inst.fakeRoot, glycin, sandbox, extraArgs, extraEnv);
    }

    static boolean pinShortcut(Context ctx, Instance inst, LinuxApp app, Bitmap iconBmp) {
        ShortcutManager sm = ctx.getSystemService(ShortcutManager.class);
        if (sm == null || !sm.isRequestPinShortcutSupported()) return false;
        Intent intent = new Intent(ShortcutLaunchActivity.ACTION_LAUNCH, null, ctx, ShortcutLaunchActivity.class);
        intent.setData(new Uri.Builder().scheme("oronix").authority("launch")
            .appendQueryParameter("instance", inst.id)
            .appendQueryParameter("app", app.key).build());
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);

        Bitmap bmp = iconBmp != null ? iconBmp : makeMonogram(app.name, 128);
        String sid = "oronix:" + inst.id + ":" + app.key;
        String shortLabel = app.name.length() > 24 ? app.name.substring(0, 24) : app.name;
        ShortcutInfo info = new ShortcutInfo.Builder(ctx, sid)
            .setShortLabel(shortLabel)
            .setLongLabel(app.name + " (" + inst.name + ")")
            .setIcon(Icon.createWithBitmap(makeShortcutBitmap(bmp)))
            .setIntent(intent)
            .build();
        try {
            return sm.requestPinShortcut(info, null);
        } catch (Throwable t) {
            return false;
        }
    }

    private static Bitmap makeShortcutBitmap(Bitmap src) {
        int size = 144;
        Bitmap out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(out);
        Paint bg = new Paint(Paint.ANTI_ALIAS_FLAG);
        bg.setColor(Color.WHITE);
        c.drawRoundRect(new RectF(0, 0, size, size), 32, 32, bg);
        int pad = 20;
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        c.drawBitmap(src, null, new RectF(pad, pad, size - pad, size - pad), p);
        return out;
    }

    static Bitmap makeMonogram(String name, int sizePx) {
        String s = (name != null && !name.trim().isEmpty()) ? name.trim() : "L";
        int cp = s.codePointAt(0);
        String ch = new String(Character.toChars(cp)).toUpperCase(I18n.currentLocale());
        int color = MONOGRAM_COLORS[Math.abs(s.hashCode()) % MONOGRAM_COLORS.length];

        Bitmap bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bmp);
        Paint bg = new Paint(Paint.ANTI_ALIAS_FLAG);
        bg.setColor(color);
        c.drawRoundRect(new RectF(0, 0, sizePx, sizePx), sizePx * 0.24f, sizePx * 0.24f, bg);

        Paint txt = new Paint(Paint.ANTI_ALIAS_FLAG);
        txt.setColor(Color.WHITE);
        txt.setTextAlign(Paint.Align.CENTER);
        txt.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        txt.setTextSize(sizePx * 0.48f);
        Paint.FontMetrics fm = txt.getFontMetrics();
        float y = sizePx / 2f - (fm.ascent + fm.descent) / 2f;
        c.drawText(ch, sizePx / 2f, y, txt);
        return bmp;
    }

    static Bitmap getCachedIcon(Context ctx, Instance inst, LinuxApp app) {
        String ck = inst.id + "|" + app.iconName;
        Bitmap m = MEM_ICONS.get(ck);
        if (m != null) return m;
        if (app.iconName == null || app.iconName.isEmpty()) return null;
        File disk = diskCacheFile(ctx, inst.id, app.iconName);
        if (disk.isFile()) {
            Bitmap b = BitmapFactory.decodeFile(disk.getPath());
            if (b != null) {
                MEM_ICONS.put(ck, b);
                return b;
            }
        }
        return null;
    }

    static void loadIconAsync(Context ctx, Instance inst, LinuxApp app, Consumer<Bitmap> onReady) {
        Context appCtx = ctx.getApplicationContext();
        Bitmap cached = getCachedIcon(appCtx, inst, app);
        if (cached != null) {
            onReady.accept(cached);
            return;
        }
        if (app.iconName == null || app.iconName.isEmpty()) {
            onReady.accept(makeMonogram(app.name, 128));
            return;
        }
        String ck = inst.id + "|" + app.iconName;
        new Thread(() -> {
            IconMatch match = findIconFile(inst.rootfsDir(), inst.effectiveHome(), app.iconName);
            Bitmap raster = null;
            if (match.rasterFile != null) {
                raster = decodeScaled(match.rasterFile, 128);
            }
            if (raster != null && !match.preferSvg) {
                MEM_ICONS.put(ck, raster);
                saveDiskCache(diskCacheFile(appCtx, inst.id, app.iconName), raster);
                Bitmap finalR = raster;
                SvgRasterizer.MAIN.post(() -> onReady.accept(finalR));
                return;
            }
            if (raster != null) {
                Bitmap interim = raster;
                SvgRasterizer.MAIN.post(() -> onReady.accept(interim));
            }
            if (match.svgFile != null) {
                boolean hadRaster = raster != null;
                Bitmap fallback = hadRaster ? raster : makeMonogram(app.name, 128);
                SvgRasterizer.enqueue(appCtx, match.svgFile, bmp -> {
                    if (bmp != null) {
                        MEM_ICONS.put(ck, bmp);
                        saveDiskCache(diskCacheFile(appCtx, inst.id, app.iconName), bmp);
                        onReady.accept(bmp);
                    } else if (!hadRaster) {
                        onReady.accept(fallback);
                    }
                });
            } else {
                Bitmap mono = makeMonogram(app.name, 128);
                SvgRasterizer.MAIN.post(() -> onReady.accept(mono));
            }
        }, "IconLoad").start();
    }

    private static File diskCacheFile(Context ctx, String instId, String iconName) {
        File dir = new File(new File(ctx.getCacheDir(), "icons"), instId);
        String hex = Integer.toHexString(iconName.hashCode());
        return new File(dir, hex + ".png");
    }

    private static void saveDiskCache(File f, Bitmap bmp) {
        try {
            if (f.getParentFile() != null) f.getParentFile().mkdirs();
            try (FileOutputStream fos = new FileOutputStream(f)) {
                bmp.compress(Bitmap.CompressFormat.PNG, 95, fos);
            }
        } catch (Throwable ignored) {}
    }

    private static final class IconMatch {
        File rasterFile;
        File svgFile;
        boolean preferSvg;
    }

    private static IconMatch findIconFile(File rootfs, String home, String name) {
        IconMatch m = new IconMatch();
        if (name.startsWith("/")) {
            File f = resolveGuestPath(rootfs, name);
            if (f != null && f.isFile()) {
                if (name.endsWith(".svg") || name.endsWith(".svgz")) { m.svgFile = f; m.preferSvg = true; }
                else m.rasterFile = f;
            }
            return m;
        }
        String[] iconRoots = withUserDir(ICON_ROOTS, "/root".equals(home) ? null : (home + "/.local/share/icons"));
        String[] rasterExts = { ".png", ".webp", ".jpg" };
        for (String root : iconRoots) {
            for (String theme : ICON_THEMES) {
                for (String sz : PNG_SIZES_HI) {
                    for (String ext : rasterExts) {
                        File f = resolveGuestPath(rootfs, root + "/" + theme + "/" + sz + "/apps/" + name + ext);
                        if (f != null && f.isFile()) { m.rasterFile = f; return m; }
                    }
                }
            }
        }
        for (String root : iconRoots) {
            for (String theme : ICON_THEMES) {
                File f = resolveGuestPath(rootfs, root + "/" + theme + "/scalable/apps/" + name + ".svg");
                if (f != null && f.isFile()) { m.svgFile = f; break; }
                File fz = resolveGuestPath(rootfs, root + "/" + theme + "/scalable/apps/" + name + ".svgz");
                if (fz != null && fz.isFile()) { m.svgFile = fz; break; }
            }
            if (m.svgFile != null) break;
        }
        for (String root : iconRoots) {
            for (String theme : ICON_THEMES) {
                for (String sz : PNG_SIZES_LO) {
                    File f = resolveGuestPath(rootfs, root + "/" + theme + "/" + sz + "/apps/" + name + ".png");
                    if (f != null && f.isFile()) { m.rasterFile = f; m.preferSvg = m.svgFile != null; return m; }
                }
            }
        }
        for (String pd : PIXMAP_DIRS) {
            for (String ext : new String[]{ "", ".png", ".webp", ".svg", ".svgz" }) {
                File f = resolveGuestPath(rootfs, pd + "/" + name + ext);
                if (f != null && f.isFile()) {
                    if (f.getName().endsWith(".svg") || f.getName().endsWith(".svgz")) {
                        if (m.svgFile == null) m.svgFile = f;
                    } else {
                        m.rasterFile = f;
                        m.preferSvg = m.svgFile != null;
                        return m;
                    }
                }
            }
        }
        m.preferSvg = m.svgFile != null;
        return m;
    }

    private static Bitmap decodeScaled(File f, int maxPx) {
        try {
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(f.getPath(), opts);
            if (opts.outWidth <= 0 || opts.outHeight <= 0) return null;
            int sample = 1;
            while (opts.outWidth / (sample * 2) >= maxPx && opts.outHeight / (sample * 2) >= maxPx) sample *= 2;
            opts.inJustDecodeBounds = false;
            opts.inSampleSize = sample;
            Bitmap b = BitmapFactory.decodeFile(f.getPath(), opts);
            if (b == null) return null;
            if (b.getWidth() > maxPx || b.getHeight() > maxPx) {
                Bitmap s = Bitmap.createScaledBitmap(b, maxPx, maxPx, true);
                if (s != b) b.recycle();
                return s;
            }
            return b;
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * Serialized off-screen WebView SVG rasterizer.
     * Loads SVG via <img src="data:image/svg+xml;base64,..."> with JS and network disabled,
     * so embedded scripts inside untrusted SVGs cannot execute.
     */
    private static final class SvgRasterizer {
        static final Handler MAIN = new Handler(Looper.getMainLooper());
        private static final int SIZE = 128;

        private static final class Job {
            final Context ctx;
            final File svg;
            final Consumer<Bitmap> cb;
            Job(Context c, File s, Consumer<Bitmap> cb) { this.ctx = c; this.svg = s; this.cb = cb; }
        }

        private static final Queue<Job> QUEUE = new ArrayDeque<>();
        private static WebView webView;
        private static boolean busy;

        static void enqueue(Context ctx, File svg, Consumer<Bitmap> cb) {
            MAIN.post(() -> {
                QUEUE.add(new Job(ctx, svg, cb));
                if (!busy) pump();
            });
        }

        private static void pump() {
            Job job = QUEUE.poll();
            if (job == null) {
                busy = false;
                return;
            }
            busy = true;
            try {
                byte[] raw;
                if (job.svg.getName().endsWith(".svgz")) {
                    try (GZIPInputStream gz = new GZIPInputStream(Files.newInputStream(job.svg.toPath()))) {
                        java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream();
                        byte[] buf = new byte[8192];
                        int n;
                        while ((n = gz.read(buf)) > 0) baos.write(buf, 0, n);
                        raw = baos.toByteArray();
                    }
                } else {
                    raw = Files.readAllBytes(job.svg.toPath());
                }
                if (raw.length == 0 || raw.length > 512 * 1024) {
                    finish(job, null);
                    return;
                }
                if (webView == null) {
                    webView = new WebView(job.ctx);
                    webView.setBackgroundColor(Color.TRANSPARENT);
                    webView.setLayerType(View.LAYER_TYPE_SOFTWARE, null);
                    WebSettings ws = webView.getSettings();
                    ws.setJavaScriptEnabled(false);
                    ws.setAllowFileAccess(false);
                    ws.setAllowContentAccess(false);
                    ws.setBlockNetworkLoads(true);
                    ws.setCacheMode(WebSettings.LOAD_NO_CACHE);
                }
                webView.measure(
                    View.MeasureSpec.makeMeasureSpec(SIZE, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(SIZE, View.MeasureSpec.EXACTLY));
                webView.layout(0, 0, SIZE, SIZE);

                final boolean[] done = { false };
                Runnable capture = () -> {
                    if (done[0]) return;
                    done[0] = true;
                    Bitmap bmp = null;
                    try {
                        Bitmap b = Bitmap.createBitmap(SIZE, SIZE, Bitmap.Config.ARGB_8888);
                        Canvas c = new Canvas(b);
                        webView.draw(c);
                        if (hasVisiblePixels(b)) bmp = b;
                        else b.recycle();
                    } catch (Throwable ignored) {}
                    finish(job, bmp);
                };
                webView.setWebViewClient(new WebViewClient() {
                    @Override public void onPageFinished(WebView view, String url) {
                        if (done[0]) return;
                        if (Build.VERSION.SDK_INT >= 23) {
                            view.postVisualStateCallback(1L, new WebView.VisualStateCallback() {
                                @Override public void onComplete(long reqId) {
                                    MAIN.postDelayed(capture, 40);
                                }
                            });
                        }
                        MAIN.postDelayed(capture, 260);
                    }
                });
                MAIN.postDelayed(capture, 1000);
                String b64 = Base64.encodeToString(raw, Base64.NO_WRAP);
                String html = "<!doctype html><html><body style='margin:0;padding:0;width:100vw;height:100vh;"
                    + "background:transparent;display:flex;align-items:center;justify-content:center;overflow:hidden'>"
                    + "<img style='width:100%;height:100%;object-fit:contain' src='data:image/svg+xml;base64," + b64 + "'/>"
                    + "</body></html>";
                webView.loadDataWithBaseURL(null, html, "text/html", "utf-8", null);
            } catch (Throwable t) {
                finish(job, null);
            }
        }

        private static void finish(Job job, Bitmap bmp) {
            try { job.cb.accept(bmp); } catch (Throwable ignored) {}
            pump();
        }

        private static boolean hasVisiblePixels(Bitmap b) {
            int w = b.getWidth(), h = b.getHeight();
            for (int y = 0; y < h; y += 8) {
                for (int x = 0; x < w; x += 8) {
                    if ((b.getPixel(x, y) >>> 24) > 12) return true;
                }
            }
            return false;
        }
    }
}
