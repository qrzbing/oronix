package today.honkai.oronix.x11;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.ContentResolver;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.PersistableBundle;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import android.util.Log;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import today.honkai.oronix.OronixClipProvider;
import today.honkai.oronix.WaylandServer;
import today.honkai.oronix.display.ExternalDisplayController;
import today.honkai.oronix.display.WaylandActivity;
import today.honkai.oronix.display.WaylandTaskController;

/**
 * Bridges Android ClipboardManager primary clip updates (text and raster images) with the
 * Wayland compositor, filtering sensitive clips, avoiding Android 12+ clipboard toast spam
 * via ClipDescription pre-checks, staging/transcoding images off the UI thread, and
 * suppressing echo loops via timestamps, MIME signatures, and own-provider URI guards.
 */
public final class WaylandClipboardBridge {
    private static final String EXTRA_IS_SENSITIVE = "android.content.extra.IS_SENSITIVE";

    private static final ExecutorService CLIP_IO = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "OronixClip");
        t.setDaemon(true);
        return t;
    });

    private static ClipboardManager.OnPrimaryClipChangedListener clipListener;
    private static boolean settingClip = false;
    private static long lastWrittenClipTs = -1L;
    private static String lastWrittenClipText = null;
    private static String lastWrittenClipMimeSig = null;
    private static Uri lastWrittenClipUri = null;
    private static volatile String lastWrittenClipFile = null;
    private static long lastSeenClipTs = -1L;
    private static String lastSeenClipText = null;
    private static String lastSeenClipMimeSig = null;
    private static Uri lastSeenClipUri = null;

    private static final AtomicInteger hostSyncSeq = new AtomicInteger(0);
    private static final AtomicInteger latestGuestGen = new AtomicInteger(0);
    private static volatile Consumer<String> castClipboardListener;

    public static void setCastClipboardListener(Consumer<String> listener) {
        castClipboardListener = listener;
    }

    private static final class BoundedOutputStream extends OutputStream {
        private final OutputStream out;
        private final long maxBytes;
        private long written = 0L;

        BoundedOutputStream(OutputStream out, long maxBytes) {
            this.out = out;
            this.maxBytes = maxBytes;
        }

        @Override
        public void write(int b) throws IOException {
            if (written + 1L > maxBytes) throw new IOException("Encoded image exceeds limit");
            out.write(b);
            written++;
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            if (written + len > maxBytes) throw new IOException("Encoded image exceeds limit");
            out.write(b, off, len);
            written += len;
        }

        @Override
        public void flush() throws IOException {
            out.flush();
        }

        @Override
        public void close() throws IOException {
            out.close();
        }
    }

    public static void onServerStarted(Context ctx) {
        if (ctx == null) return;
        File dir = OronixClipProvider.clipDir(ctx);
        WaylandServer.setClipboardDirNative(dir.getAbsolutePath());
        CLIP_IO.execute(() -> {
            String keepGuest = lastWrittenClipFile;
            File[] list = dir.listFiles();
            if (list != null) {
                for (File f : list) {
                    if (!f.isFile()) continue;
                    String name = f.getName();
                    if (name.startsWith("h-") || name.endsWith(".tmp") || name.startsWith(".")) {
                        deleteQuietly(f);
                    } else if (name.startsWith("g-")) {
                        if (keepGuest == null || !keepGuest.equals(name)) {
                            deleteQuietly(f);
                        }
                    }
                }
            }
        });
    }

    public static void registerListener() {
        WaylandServer.MAIN.post(() -> {
            Context appCtx = WaylandServer.appContext();
            if (!WaylandServer.isRunning() || appCtx == null || clipListener != null) return;
            try {
                ClipboardManager cm = (ClipboardManager) appCtx.getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm != null) {
                    clipListener = () -> {
                        Activity fg = WaylandTaskController.foregroundActivity();
                        if (fg != null && fg.hasWindowFocus()
                                && (fg instanceof WaylandActivity || ExternalDisplayController.isControllerActivity(fg))) {
                            syncClipboardFromAndroid(fg);
                        }
                    };
                    cm.addPrimaryClipChangedListener(clipListener);
                }
            } catch (Throwable t) {
                Log.w(WaylandServer.TAG, "Clipboard listener registration failed: " + t);
            }
        });
    }

    public static void resetOnStop() {
        Context appCtx = WaylandServer.appContext();
        if (clipListener != null && appCtx != null) {
            try {
                ClipboardManager cm = (ClipboardManager) appCtx.getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm != null) cm.removePrimaryClipChangedListener(clipListener);
            } catch (Throwable ignored) {}
        }
        clipListener = null;
        hostSyncSeq.incrementAndGet();
        latestGuestGen.incrementAndGet();

        String preserveGuestFile = null;
        if (appCtx != null && lastWrittenClipFile != null && lastWrittenClipTs > 0L) {
            try {
                ClipboardManager cm = (ClipboardManager) appCtx.getSystemService(Context.CLIPBOARD_SERVICE);
                ClipDescription desc = cm != null ? cm.getPrimaryClipDescription() : null;
                long curTs = desc != null ? desc.getTimestamp() : -1L;
                String curSig = ClipboardLogic.mimeSignature(extractMimes(desc));
                if (ClipboardLogic.shouldSkipByTimestamp(curTs, curSig, lastWrittenClipTs, lastWrittenClipMimeSig)) {
                    preserveGuestFile = lastWrittenClipFile;
                }
            } catch (Throwable ignored) {}
        }

        if (preserveGuestFile == null) {
            lastWrittenClipTs = -1L;
            lastWrittenClipMimeSig = null;
            lastWrittenClipUri = null;
            lastWrittenClipFile = null;
        }
        lastWrittenClipText = null;
        lastSeenClipTs = -1L;
        lastSeenClipText = null;
        lastSeenClipMimeSig = null;
        lastSeenClipUri = null;

        if (appCtx != null && !WaylandServer.isRunning()) {
            final Context ctx = appCtx;
            final String keepGuest = preserveGuestFile;
            CLIP_IO.execute(() -> {
                if (WaylandServer.isRunning()) return;
                File dir = new File(ctx.getCacheDir(), "clip");
                File[] list = dir.listFiles();
                if (list == null) return;
                for (File f : list) {
                    if (!f.isFile()) continue;
                    String name = f.getName();
                    if (name.startsWith("h-") || name.endsWith(".tmp") || name.startsWith(".")) {
                        deleteQuietly(f);
                    } else if (name.startsWith("g-")) {
                        if (keepGuest == null || !keepGuest.equals(name)) {
                            deleteQuietly(f);
                        }
                    }
                }
            });
        }
    }

    private static boolean isSensitiveClip(ClipDescription desc) {
        if (desc == null) return false;
        PersistableBundle extras = desc.getExtras();
        return extras != null && extras.getBoolean(EXTRA_IS_SENSITIVE, false);
    }

    private static String[] extractMimes(ClipDescription desc) {
        if (desc == null) return null;
        int n = desc.getMimeTypeCount();
        if (n <= 0) return null;
        String[] mimes = new String[n];
        for (int i = 0; i < n; i++) mimes[i] = desc.getMimeType(i);
        return mimes;
    }

    private static boolean isImageClipUri(Context ctx, Uri uri, String[] descMimes) {
        if (uri == null) return false;
        String scheme = uri.getScheme();
        if (!ContentResolver.SCHEME_CONTENT.equals(scheme) && !ContentResolver.SCHEME_FILE.equals(scheme)) {
            return false;
        }
        if (descMimes != null) {
            for (String m : descMimes) {
                if (m != null && m.trim().toLowerCase(Locale.US).startsWith("image/")) {
                    return true;
                }
            }
        }
        try {
            String resolved = ctx.getContentResolver().getType(uri);
            if (resolved != null && resolved.trim().toLowerCase(Locale.US).startsWith("image/")) {
                return true;
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private static boolean sameNullable(Object a, Object b) {
        return a == b || (a != null && a.equals(b));
    }

    public static void syncClipboardFromAndroid(Context ctx) {
        if (!WaylandServer.isRunning() || ctx == null || settingClip) return;
        try {
            ClipboardManager cm = (ClipboardManager) ctx.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm == null) return;

            /* Pre-check ClipDescription BEFORE getPrimaryClip() to avoid Android 12+ toast spam. */
            ClipDescription desc = cm.getPrimaryClipDescription();
            if (desc == null || isSensitiveClip(desc)) return;
            long ts = desc.getTimestamp();
            String[] descMimes = extractMimes(desc);
            String mimeSig = ClipboardLogic.mimeSignature(descMimes);
            if (ClipboardLogic.shouldSkipByTimestamp(ts, mimeSig, lastWrittenClipTs, lastWrittenClipMimeSig)) return;
            if (ClipboardLogic.shouldSkipByTimestamp(ts, mimeSig, lastSeenClipTs, lastSeenClipMimeSig)) return;

            ClipData cd = cm.getPrimaryClip();
            if (cd == null || cd.getItemCount() == 0) return;
            ClipDescription cdDesc = cd.getDescription();
            if (cdDesc != null) {
                if (isSensitiveClip(cdDesc)) return;
                long cdTs = cdDesc.getTimestamp();
                if (cdTs > 0L) ts = cdTs;
                descMimes = extractMimes(cdDesc);
                mimeSig = ClipboardLogic.mimeSignature(descMimes);
            }

            ClipData.Item item = cd.getItemAt(0);
            Uri uri = item.getUri();
            CharSequence explicitCs = item.getText();
            String explicitText = explicitCs != null ? explicitCs.toString() : null;

            /* Own-URI loop guard: never echo our own guest clipboard provider URI back to Wayland. */
            if (uri != null && ClipboardLogic.isOwnProviderUri(uri.getAuthority(), OronixClipProvider.AUTHORITY)) {
                lastSeenClipTs = ts;
                lastSeenClipMimeSig = mimeSig;
                lastSeenClipUri = uri;
                lastSeenClipText = null;
                return;
            }

            if (uri != null && isImageClipUri(ctx, uri, descMimes)) {
                /* Never call coerceToText() on image/* URIs (it yields the content:// string). */
                if (sameNullable(uri, lastSeenClipUri) && sameNullable(explicitText, lastSeenClipText)
                    && (ts <= 0L || ts == lastSeenClipTs)) {
                    return;
                }
                lastSeenClipTs = ts;
                lastSeenClipMimeSig = mimeSig;
                lastSeenClipUri = uri;
                lastSeenClipText = explicitText;

                final Context appCtx = ctx.getApplicationContext();
                final int expectedGen = WaylandServer.selectionGen();
                final int seq = hostSyncSeq.incrementAndGet();
                CLIP_IO.execute(() -> stageHostImage(appCtx, uri, explicitText, expectedGen, seq));
                return;
            }

            /* Pure text synchronous fast-path */
            CharSequence cs = item.coerceToText(ctx);
            String text = cs != null ? cs.toString() : "";
            if (lastWrittenClipUri == null && text.equals(lastWrittenClipText)
                && (ts <= 0L || ts == lastWrittenClipTs)) {
                return;
            }
            if (lastSeenClipUri == null && text.equals(lastSeenClipText)
                && (ts <= 0L || ts == lastSeenClipTs)) {
                return;
            }
            lastSeenClipTs = ts;
            lastSeenClipMimeSig = mimeSig;
            lastSeenClipText = text;
            lastSeenClipUri = null;
            hostSyncSeq.incrementAndGet();
            WaylandServer.setHostClipboardNative(text.isEmpty() ? null : text.getBytes(StandardCharsets.UTF_8));
        } catch (Throwable t) {
            Log.w(WaylandServer.TAG, "getPrimaryClip failed: " + t);
        }
    }

    private static void stageHostImage(Context appCtx, Uri uri, String explicitText, int expectedGen, int seq) {
        if (!WaylandServer.isRunning() || seq != hostSyncSeq.get()) return;

        File dir = OronixClipProvider.clipDir(appCtx);
        File tmpFile = new File(dir, ".h-" + seq + ".tmp");
        File pngTmp = new File(dir, ".h-" + seq + "-png.tmp");
        File pngFile = new File(dir, "h-" + seq + ".png");
        File jpgFile = new File(dir, "h-" + seq + ".jpg");

        byte[] header = new byte[32];
        int headerLen = 0;
        long total = 0L;

        try {
            try (InputStream is = appCtx.getContentResolver().openInputStream(uri)) {
                if (is == null) return;
                try (OutputStream os = new BufferedOutputStream(new FileOutputStream(tmpFile), 32768)) {
                    byte[] buf = new byte[32768];
                    int r;
                    while ((r = is.read(buf)) != -1) {
                        if (!WaylandServer.isRunning() || seq != hostSyncSeq.get()) {
                            deleteQuietly(tmpFile);
                            return;
                        }
                        if (total + r > ClipboardLogic.MAX_IMAGE_BYTES) {
                            Log.w(WaylandServer.TAG, "Host clipboard image exceeds 16 MiB limit; skipping");
                            deleteQuietly(tmpFile);
                            return;
                        }
                        if (headerLen < header.length) {
                            int copy = Math.min(r, header.length - headerLen);
                            System.arraycopy(buf, 0, header, headerLen, copy);
                            headerLen += copy;
                        }
                        os.write(buf, 0, r);
                        total += r;
                    }
                    os.flush();
                }
            }
            if (total <= 0L) {
                deleteQuietly(tmpFile);
                return;
            }
            if (!WaylandServer.isRunning() || seq != hostSyncSeq.get()) {
                deleteQuietly(tmpFile);
                return;
            }

            String detected = ClipboardLogic.detectImageMime(header, headerLen);
            boolean hasPng = false;
            boolean hasJpeg = false;
            boolean pngDownscaled = false;

            if ("image/png".equals(detected)) {
                deleteQuietly(pngFile);
                if (tmpFile.renameTo(pngFile)) {
                    hasPng = true;
                } else {
                    deleteQuietly(tmpFile);
                }
            } else if ("image/jpeg".equals(detected)) {
                deleteQuietly(jpgFile);
                if (tmpFile.renameTo(jpgFile)) {
                    hasJpeg = true;
                    int sample = transcodeToPng(jpgFile, pngFile, pngTmp);
                    if (sample >= 1) {
                        hasPng = true;
                        pngDownscaled = sample > 1;
                    }
                } else {
                    deleteQuietly(tmpFile);
                }
            } else {
                try {
                    int sample = transcodeToPng(tmpFile, pngFile, pngTmp);
                    if (sample >= 1) {
                        hasPng = true;
                        pngDownscaled = sample > 1;
                    }
                } finally {
                    deleteQuietly(tmpFile);
                }
            }

            String[] offerMimes = ClipboardLogic.buildHostOfferMimes(hasPng, hasJpeg, pngDownscaled);
            String[] offerPaths = new String[offerMimes.length];
            for (int i = 0; i < offerMimes.length; i++) {
                offerPaths[i] = "image/jpeg".equals(offerMimes[i])
                    ? jpgFile.getAbsolutePath()
                    : pngFile.getAbsolutePath();
            }
            byte[] utf8 = (explicitText != null && !explicitText.isEmpty())
                ? explicitText.getBytes(StandardCharsets.UTF_8) : null;

            if (offerMimes.length == 0 && utf8 == null) {
                deleteQuietly(pngFile);
                deleteQuietly(jpgFile);
                return;
            }
            if (!WaylandServer.isRunning() || seq != hostSyncSeq.get()) {
                deleteQuietly(pngFile);
                deleteQuietly(jpgFile);
                return;
            }

            boolean committed = WaylandServer.setHostClipboardRichNative(expectedGen, utf8, offerMimes, offerPaths);
            if (committed) {
                String keepPng = hasPng ? pngFile.getName() : null;
                String keepJpg = hasJpeg ? jpgFile.getName() : null;
                File[] list = dir.listFiles();
                if (list != null) {
                    for (File f : list) {
                        if (!f.isFile()) continue;
                        String name = f.getName();
                        if (name.startsWith("h-")
                            && !name.equals(keepPng)
                            && !name.equals(keepJpg)) {
                            deleteQuietly(f);
                        }
                    }
                }
            } else {
                deleteQuietly(pngFile);
                deleteQuietly(jpgFile);
            }
        } catch (Throwable t) {
            Log.w(WaylandServer.TAG, "Host clipboard image staging failed: " + t);
            deleteQuietly(tmpFile);
            deleteQuietly(pngTmp);
            deleteQuietly(pngFile);
            deleteQuietly(jpgFile);
        } finally {
            deleteQuietly(tmpFile);
            deleteQuietly(pngTmp);
        }
    }

    /**
     * Bounded two-pass BitmapFactory transcode to PNG (max 4096px / 16MP, output <= 16 MiB).
     * Returns inSampleSize (>= 1) on success, or -1 on error / OOM / oversize output.
     */
    private static int transcodeToPng(File srcFile, File dstPngFile, File tmpPngFile) {
        Bitmap bmp = null;
        try {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(srcFile.getAbsolutePath(), bounds);
            int sample = ClipboardLogic.computeSampleSize(
                bounds.outWidth, bounds.outHeight,
                ClipboardLogic.MAX_TRANSCODE_DIM, ClipboardLogic.MAX_TRANSCODE_PIXELS);
            if (sample < 1) return -1;

            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inSampleSize = sample;
            opts.inPreferredConfig = Bitmap.Config.ARGB_8888;
            bmp = BitmapFactory.decodeFile(srcFile.getAbsolutePath(), opts);
            if (bmp == null) return -1;

            deleteQuietly(tmpPngFile);
            try (OutputStream os = new BoundedOutputStream(
                new BufferedOutputStream(new FileOutputStream(tmpPngFile), 32768),
                ClipboardLogic.MAX_IMAGE_BYTES)) {
                if (!bmp.compress(Bitmap.CompressFormat.PNG, 100, os)) {
                    deleteQuietly(tmpPngFile);
                    return -1;
                }
                os.flush();
            }
            long outLen = tmpPngFile.length();
            if (outLen <= 0L || outLen > ClipboardLogic.MAX_IMAGE_BYTES) {
                deleteQuietly(tmpPngFile);
                return -1;
            }
            deleteQuietly(dstPngFile);
            if (!tmpPngFile.renameTo(dstPngFile)) {
                deleteQuietly(tmpPngFile);
                return -1;
            }
            return sample;
        } catch (OutOfMemoryError oom) {
            Log.w(WaylandServer.TAG, "Clipboard image transcode OOM: " + srcFile.getName());
            deleteQuietly(tmpPngFile);
            deleteQuietly(dstPngFile);
            return -1;
        } catch (Throwable t) {
            Log.w(WaylandServer.TAG, "Clipboard image transcode failed: " + t);
            deleteQuietly(tmpPngFile);
            deleteQuietly(dstPngFile);
            return -1;
        } finally {
            if (bmp != null) bmp.recycle();
        }
    }

    public static void onGuestClipboard(byte[] utf8) {
        hostSyncSeq.incrementAndGet();
        latestGuestGen.set(WaylandServer.selectionGen());
        Consumer<String> castCb = castClipboardListener;
        if (castCb != null && WaylandServer.isRunning() && utf8 != null && utf8.length > 0) {
            String text = new String(utf8, StandardCharsets.UTF_8);
            try { castCb.accept(text); } catch (Throwable ignored) {}
        }
        WaylandServer.MAIN.post(() -> {
            Context appCtx = WaylandServer.appContext();
            if (!WaylandServer.isRunning() || utf8 == null || utf8.length == 0 || appCtx == null) return;
            String text = new String(utf8, StandardCharsets.UTF_8);
            try {
                ClipboardManager cm = (ClipboardManager) appCtx.getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm == null) return;
                settingClip = true;
                try {
                    lastWrittenClipText = text;
                    lastWrittenClipUri = null;
                    lastWrittenClipFile = null;
                    cm.setPrimaryClip(ClipData.newPlainText("Oronix", text));
                    ClipDescription desc = cm.getPrimaryClipDescription();
                    lastWrittenClipTs = desc != null ? desc.getTimestamp() : -1L;
                    lastWrittenClipMimeSig = ClipboardLogic.mimeSignature(extractMimes(desc));
                    lastSeenClipTs = lastWrittenClipTs;
                    lastSeenClipMimeSig = lastWrittenClipMimeSig;
                    lastSeenClipText = text;
                    lastSeenClipUri = null;
                } finally {
                    settingClip = false;
                }
            } catch (Throwable t) {
                Log.w(WaylandServer.TAG, "setPrimaryClip failed: " + t);
            }
        });
    }

    public static void onGuestClipboardFile(int gen, String path, String mime) {
        latestGuestGen.set(gen);
        hostSyncSeq.incrementAndGet();
        if (path == null || path.isEmpty()) return;
        CLIP_IO.execute(() -> processGuestImageFile(gen, path, mime));
    }

    private static void processGuestImageFile(int gen, String path, String declaredMime) {
        Context appCtx = WaylandServer.appContext();
        if (!WaylandServer.isRunning() || appCtx == null) return;
        File clipDir = OronixClipProvider.clipDir(appCtx);
        File canonDir;
        File rawFile;
        File canonFile;
        try {
            canonDir = clipDir.getCanonicalFile();
            rawFile = new File(path);
            canonFile = rawFile.getCanonicalFile();
        } catch (IOException e) {
            return;
        }
        File parent = canonFile.getParentFile();
        if (parent == null || !parent.equals(canonDir)) return;

        try {
            StructStat st = Os.lstat(rawFile.getAbsolutePath());
            if (!OsConstants.S_ISREG(st.st_mode)) return;
        } catch (Throwable t) {
            return;
        }

        long flen = canonFile.length();
        if (flen <= 0L || flen > ClipboardLogic.MAX_IMAGE_BYTES) {
            deleteQuietly(canonFile);
            return;
        }

        byte[] header = new byte[32];
        int headerLen = 0;
        try (FileInputStream fis = new FileInputStream(canonFile)) {
            int r = fis.read(header);
            if (r > 0) headerLen = r;
        } catch (IOException e) {
            deleteQuietly(canonFile);
            return;
        }

        String detected = ClipboardLogic.detectImageMime(header, headerLen);
        if (detected == null) {
            Log.w(WaylandServer.TAG, "Rejected guest clipboard file with invalid image magic (declared=" + declaredMime + ")");
            deleteQuietly(canonFile);
            return;
        }

        String origName = canonFile.getName();
        int dot = origName.lastIndexOf('.');
        if (dot <= 2 || !origName.startsWith("g-")) {
            deleteQuietly(canonFile);
            return;
        }
        String stem = origName.substring(0, dot);
        String curExt = origName.substring(dot + 1);
        File finalFile = canonFile;

        if ("image/bmp".equals(detected)) {
            File dstPng = new File(canonDir, stem + ".png");
            File tmpPng = new File(canonDir, "." + stem + "-bmp.tmp");
            int sample = transcodeToPng(canonFile, dstPng, tmpPng);
            deleteQuietly(canonFile);
            if (sample < 1) return;
            finalFile = dstPng;
        } else {
            String wantExt = ClipboardLogic.extensionForImageMime(detected);
            if (wantExt == null || "bmp".equals(wantExt)) {
                deleteQuietly(canonFile);
                return;
            }
            if (!wantExt.equals(curExt)) {
                File renamed = new File(canonDir, stem + "." + wantExt);
                deleteQuietly(renamed);
                if (!canonFile.renameTo(renamed)) {
                    deleteQuietly(canonFile);
                    return;
                }
                finalFile = renamed;
            }
        }

        final String readyName = ClipboardLogic.parseProviderFileName(finalFile.getName());
        if (readyName == null) {
            deleteQuietly(finalFile);
            return;
        }

        /* LRU-evict old guest clipboard files while always protecting the newly ready file. */
        File[] list = canonDir.listFiles();
        if (list != null) {
            List<ClipboardLogic.FileEntry> entries = new ArrayList<>();
            for (File f : list) {
                if (!f.isFile()) continue;
                String n = f.getName();
                if (n.startsWith("g-")) {
                    entries.add(new ClipboardLogic.FileEntry(n, f.lastModified(), f.length()));
                }
            }
            List<String> evict = ClipboardLogic.selectEvictions(
                entries, readyName, ClipboardLogic.MAX_GUEST_FILES, ClipboardLogic.MAX_GUEST_CACHE_BYTES);
            for (String name : evict) {
                deleteQuietly(new File(canonDir, name));
            }
        }

        if (!WaylandServer.isRunning() || gen != latestGuestGen.get()) return;

        WaylandServer.MAIN.post(() -> {
            Context ctx = WaylandServer.appContext();
            if (!WaylandServer.isRunning() || ctx == null || gen != latestGuestGen.get()) return;
            try {
                ClipboardManager cm = (ClipboardManager) ctx.getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm == null) return;
                Uri uri = OronixClipProvider.buildUri(readyName);
                settingClip = true;
                try {
                    ClipData cd = ClipData.newUri(ctx.getContentResolver(), "Oronix", uri);
                    cm.setPrimaryClip(cd);
                    ClipDescription desc = cm.getPrimaryClipDescription();
                    lastWrittenClipTs = desc != null ? desc.getTimestamp() : -1L;
                    lastWrittenClipMimeSig = ClipboardLogic.mimeSignature(extractMimes(desc));
                    lastWrittenClipText = null;
                    lastWrittenClipUri = uri;
                    lastWrittenClipFile = readyName;
                    lastSeenClipTs = lastWrittenClipTs;
                    lastSeenClipMimeSig = lastWrittenClipMimeSig;
                    lastSeenClipText = null;
                    lastSeenClipUri = uri;
                } finally {
                    settingClip = false;
                }
            } catch (Throwable t) {
                Log.w(WaylandServer.TAG, "setPrimaryClip(image) failed: " + t);
            }
        });
    }

    private static void deleteQuietly(File f) {
        if (f != null && f.exists()) {
            //noinspection ResultOfMethodCallIgnored
            f.delete();
        }
    }
}
