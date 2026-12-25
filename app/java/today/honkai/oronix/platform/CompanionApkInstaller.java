package today.honkai.oronix.platform;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.ref.WeakReference;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import today.honkai.oronix.core.AppLogStore;
import today.honkai.oronix.core.CompanionPackageVerifier;
import today.honkai.oronix.core.GithubMirrorPolicy;
import today.honkai.oronix.core.HttpClient;
import today.honkai.oronix.core.MirrorLogic;
import today.honkai.oronix.core.PosixFs;
import today.honkai.oronix.core.PrefsStore;
import today.honkai.oronix.core.UpdateManifestLogic;

/**
 * SHA-256 and same-single-signer verified APK downloader and Android {@link PackageInstaller}
 * session committer for Oronix self-updates and official companion APKs (KeyBridge / Desktop).
 *
 * <p>Strictly verifies:
 * <ol>
 *   <li>Official GitHub URL allowlist ({@link UpdateManifestLogic#isAllowedOfficialUrl}).</li>
 *   <li>Streaming SHA-256 digest equality (constant-time {@link MessageDigest#isEqual}) and size cap.</li>
 *   <li>Pre-install archive identity: exact {@code packageName}, minimum {@code versionCode},
 *       and sole-signer SHA-256 match against the running Oronix host APK.</li>
 * </ol>
 * Temporary staged APK files are always removed in {@code finally}.
 */
public final class CompanionApkInstaller {
    private static final String STAGE_DIR_NAME = "apk-stage";
    private static final long COMMIT_AWAIT_SECONDS = 15L;
    private static final long RECEIVER_MAX_LIFETIME_MS = 180_000L;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final SecureRandom RNG = new SecureRandom();

    public enum Stage {
        CONNECTING,
        DOWNLOADING,
        VERIFYING,
        INSTALLING
    }

    public interface ProgressCallback {
        void onProgress(Stage stage, int percent, long doneBytes, long totalBytes);
    }

    public static final class InstallResult {
        public final boolean launchedInstaller;
        public final String errorMessage;

        public InstallResult(boolean launchedInstaller, String errorMessage) {
            this.launchedInstaller = launchedInstaller;
            this.errorMessage = errorMessage != null ? errorMessage : "";
        }

        public static InstallResult launched() {
            return new InstallResult(true, "");
        }

        public static InstallResult failed(String errorMessage) {
            return new InstallResult(false, errorMessage);
        }
    }

    private CompanionApkInstaller() {}

    /** Returns {@code true} if the user has granted "Install unknown apps" permission to Oronix. */
    public static boolean canRequestPackageInstalls(Context ctx) {
        if (ctx == null) return false;
        try {
            PackageManager pm = ctx.getApplicationContext().getPackageManager();
            return pm != null && pm.canRequestPackageInstalls();
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** Builds the system Settings intent to grant "Install unknown apps" permission for Oronix. */
    public static Intent buildUnknownSourcesIntent(Context ctx) {
        String pkg = (ctx != null && ctx.getPackageName() != null && !ctx.getPackageName().isEmpty())
            ? ctx.getPackageName() : UpdateManifestLogic.HOST_PACKAGE;
        return new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + pkg));
    }

    /**
     * Downloads an official APK with proxy/mirror/PAT support, verifies its SHA-256 digest and
     * same-single-signer certificate BEFORE calling {@link PackageInstaller}, streams it into
     * a {@link PackageInstaller.Session}, and launches the system install confirmation UI.
     *
     * @throws IOException on network, verification, cancellation, or PackageInstaller failure.
     */
    public static InstallResult downloadVerifyAndInstall(
            Activity act,
            String expectedPkg,
            int expectedMinVersionCode,
            String apkUrl,
            String expectedSha256,
            long expectedSizeBytes,
            HttpClient.CancelToken cancel,
            ProgressCallback progress) throws IOException {
        if (act == null || act.isFinishing() || act.isDestroyed()) {
            throw new IOException("Activity is unavailable");
        }
        String pkg = expectedPkg != null ? expectedPkg.trim() : "";
        if (!isValidPackageName(pkg)) {
            throw new IOException("Invalid target package name");
        }
        String cleanUrl = apkUrl != null ? apkUrl.trim() : "";
        if (!UpdateManifestLogic.isAllowedOfficialUrl(cleanUrl)) {
            throw new IOException("Disallowed APK download URL");
        }
        String normSha = UpdateManifestLogic.normalizeSha256(expectedSha256);
        if (!UpdateManifestLogic.isValidSha256(normSha)) {
            throw new IOException("Invalid expected APK SHA-256");
        }
        if (expectedSizeBytes < 0L || expectedSizeBytes > UpdateManifestLogic.MAX_APK_BYTES) {
            throw new IOException("APK size exceeds allowed limit");
        }
        if (expectedMinVersionCode <= 0) {
            throw new IOException("Invalid expected APK versionCode");
        }
        if (!canRequestPackageInstalls(act)) {
            throw new IOException("Install unknown apps permission required");
        }
        if (cancel != null) cancel.check();

        Context app = act.getApplicationContext();
        File stageDir = new File(app.getCacheDir(), STAGE_DIR_NAME);
        if (!PosixFs.ensurePrivateDirNoFollow(stageDir, 0700)) {
            throw new IOException("Unable to prepare private APK staging directory");
        }

        String safeBase = pkg.replaceAll("[^A-Za-z0-9._-]", "_");
        File tmpApk = new File(stageDir,
            safeBase + "-" + System.nanoTime() + "-" + PosixFs.TMP_SEQ.incrementAndGet() + ".apk.tmp");

        try {
            /* 1. Download with proxy + GitHub mirror failover + PAT + streaming SHA-256 verification. */
            long actualSize = downloadAndVerifySha256(
                app, cleanUrl, normSha, expectedSizeBytes, tmpApk, cancel, progress);

            /* 2. Pre-verify archive packageName, versionCode, and exact same-single-signer BEFORE PackageInstaller. */
            if (cancel != null) cancel.check();
            reportProgress(progress, Stage.VERIFYING, 85, actualSize, actualSize);
            verifyStagedApkSignatureAndIdentity(app, tmpApk, pkg, expectedMinVersionCode);

            /* 3. Stream verified APK into PackageInstaller.Session and launch system confirmation UI. */
            if (cancel != null) cancel.check();
            reportProgress(progress, Stage.INSTALLING, 92, actualSize, actualSize);
            InstallResult res = commitToPackageInstaller(act, app, tmpApk, pkg, actualSize, cancel, progress);
            if (!res.launchedInstaller) {
                throw new IOException(!res.errorMessage.isEmpty()
                    ? res.errorMessage : "PackageInstaller failed");
            }
            AppLogStore.append("", AppLogStore.CAT_EVENT, "hub",
                "Verified APK handed off to PackageInstaller: " + pkg + " (" + actualSize + " B)");
            return res;
        } finally {
            PosixFs.removeIfFileOrSymlink(tmpApk);
        }
    }

    private static long downloadAndVerifySha256(
            Context app,
            String apkUrl,
            String expectedSha256Hex,
            long expectedSizeBytes,
            File dst,
            HttpClient.CancelToken cancel,
            ProgressCallback progress) throws IOException {
        byte[] expectedDigest = hexToBytes(expectedSha256Hex);
        String rawProxy = PrefsStore.getProxy(app);
        Proxy proxy = HttpClient.parseProxy(rawProxy);
        List<GithubMirrorPolicy.CandidateUrl> candidates =
            PrefsStore.githubCandidateUrls(app, apkUrl, rawProxy);
        if (candidates.isEmpty()) {
            throw new IOException("No candidate URL for APK download");
        }

        IOException lastErr = null;
        for (GithubMirrorPolicy.CandidateUrl cand : candidates) {
            if (cancel != null) cancel.check();
            /* Strictly enforce HTTPS-only and non-loopback even when user configured a custom mirror. */
            if (MirrorLogic.validateHttpRedirect("https://github.com/", "https://github.com/", cand.url) != null) {
                continue;
            }
            PosixFs.removeIfFileOrSymlink(dst);
            reportProgress(progress, Stage.CONNECTING, 0, 0L, expectedSizeBytes);
            int timeout = cand.isMirrored() ? GithubMirrorPolicy.MIRROR_CONNECT_TIMEOUT_MS : 15000;
            HttpURLConnection conn = null;
            try {
                conn = HttpClient.openFollowingRedirects(
                    app, cand.url, proxy, MirrorLogic.ACCEPT_ANY, null, null, timeout, cancel);
                long contentLen = conn.getContentLengthLong();
                if (contentLen > UpdateManifestLogic.MAX_APK_BYTES) {
                    throw new IOException("APK exceeds maximum allowed size");
                }
                if (expectedSizeBytes > 0L && contentLen > 0L && contentLen != expectedSizeBytes) {
                    throw new IOException("APK Content-Length mismatch");
                }
                long total = contentLen > 0L ? contentLen : expectedSizeBytes;

                MessageDigest md;
                try {
                    md = MessageDigest.getInstance("SHA-256");
                } catch (NoSuchAlgorithmException e) {
                    throw new IOException("SHA-256 unavailable", e);
                }

                long done = 0L;
                long lastCb = 0L;
                FileDescriptor fd = null;
                try {
                    fd = Os.open(dst.getPath(),
                        OsConstants.O_WRONLY | OsConstants.O_CREAT | OsConstants.O_EXCL | OsConstants.O_NOFOLLOW,
                        0600);
                    FileOutputStream fos = new FileOutputStream(fd);
                    fd = null; /* Ownership transferred to FileOutputStream. */
                    try (InputStream in = new BufferedInputStream(conn.getInputStream(), 65536);
                         FileOutputStream out = fos) {
                        byte[] buf = new byte[65536];
                        int n;
                        while ((n = in.read(buf)) > 0) {
                            if (cancel != null) cancel.check();
                            done += n;
                            if (done > UpdateManifestLogic.MAX_APK_BYTES) {
                                throw new IOException("APK exceeds maximum allowed size");
                            }
                            md.update(buf, 0, n);
                            out.write(buf, 0, n);
                            if (done - lastCb >= 65536L || (total > 0L && done == total)) {
                                lastCb = done;
                                int pct = total > 0L ? (5 + (int) Math.min(75L, (done * 75L) / total)) : 35;
                                reportProgress(progress, Stage.DOWNLOADING, pct, done, total);
                            }
                        }
                        if (cancel != null) cancel.check();
                        out.flush();
                        out.getFD().sync();
                    }
                } catch (ErrnoException ee) {
                    throw new IOException("Failed to create staged APK: " + ee.getMessage(), ee);
                } finally {
                    if (fd != null) {
                        try { Os.close(fd); } catch (Throwable ignored) {}
                    }
                }

                if (done <= 0L || (expectedSizeBytes > 0L && done != expectedSizeBytes)) {
                    throw new IOException("Downloaded APK size mismatch");
                }
                byte[] actualDigest = md.digest();
                if (!MessageDigest.isEqual(expectedDigest, actualDigest)) {
                    throw new IOException("APK SHA-256 verification failed");
                }
                recordMirrorOk(cand);
                reportProgress(progress, Stage.DOWNLOADING, 80, done, done);
                return done;
            } catch (HttpClient.CancelledException ce) {
                PosixFs.removeIfFileOrSymlink(dst);
                throw ce;
            } catch (IOException e) {
                PosixFs.removeIfFileOrSymlink(dst);
                if (cancel != null && cancel.isCancelled()) {
                    throw new HttpClient.CancelledException();
                }
                lastErr = e;
                recordMirrorFail(cand);
            } finally {
                if (conn != null) {
                    if (cancel != null) cancel.conn.compareAndSet(conn, null);
                    conn.disconnect();
                }
            }
        }
        throw lastErr != null ? lastErr : new IOException("Failed to download APK");
    }

    private static void verifyStagedApkSignatureAndIdentity(
            Context app, File apkFile, String expectedPkg, int expectedMinVersionCode) throws IOException {
        PackageManager pm = app.getPackageManager();
        if (pm == null) throw new IOException("PackageManager unavailable");

        PackageInfo selfPi = CompanionPackageVerifier.getPackageInfoCompat(
            pm, app.getPackageName(), PackageManager.GET_SIGNING_CERTIFICATES);
        byte[] selfSigner = CompanionPackageVerifier.singleSignerSha256(selfPi);
        if (selfSigner == null) {
            throw new IOException("Unable to verify host signing certificate");
        }

        PackageInfo archivePi = getPackageArchiveInfoCompat(
            pm, apkFile.getAbsolutePath(), PackageManager.GET_SIGNING_CERTIFICATES);
        if (archivePi == null) {
            throw new IOException("Downloaded file is not a valid signed APK");
        }
        if (!expectedPkg.equals(archivePi.packageName)) {
            throw new IOException("APK package mismatch: expected " + expectedPkg
                + ", got " + archivePi.packageName);
        }
        long archiveCode = archivePi.getLongVersionCode();
        if (archiveCode <= 0L || (expectedMinVersionCode > 0 && archiveCode < expectedMinVersionCode)) {
            throw new IOException("APK versionCode mismatch: expected >= "
                + expectedMinVersionCode + ", got " + archiveCode);
        }
        if (expectedPkg.equals(app.getPackageName()) && selfPi != null
                && archiveCode < selfPi.getLongVersionCode()) {
            throw new IOException("Refusing host APK downgrade: installed "
                + selfPi.getLongVersionCode() + ", got " + archiveCode);
        }
        byte[] archiveSigner = CompanionPackageVerifier.singleSignerSha256(archivePi);
        if (archiveSigner == null || !MessageDigest.isEqual(selfSigner, archiveSigner)) {
            throw new IOException("APK signing certificate does not match Oronix");
        }
    }

    private static InstallResult commitToPackageInstaller(
            Activity act,
            Context app,
            File apkFile,
            String expectedPkg,
            long apkSize,
            HttpClient.CancelToken cancel,
            ProgressCallback progress) throws IOException {
        PackageInstaller installer = app.getPackageManager().getPackageInstaller();
        PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(
            PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        params.setAppPackageName(expectedPkg);
        params.setSize(apkSize);

        int sessionId = installer.createSession(params);
        String action = app.getPackageName() + ".ACTION_INSTALL_COMMIT." + sessionId + "." + randomHex8();

        WeakReference<Activity> actRef = new WeakReference<>(act);
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<InstallResult> resultRef = new AtomicReference<>();
        AtomicBoolean unregistered = new AtomicBoolean(false);
        AtomicReference<BroadcastReceiver> receiverRef = new AtomicReference<>();

        final Runnable[] unregisterRef = { null };
        Runnable unregisterSafe = () -> {
            if (unregistered.compareAndSet(false, true)) {
                Runnable selfCb = unregisterRef[0];
                if (selfCb != null) MAIN.removeCallbacks(selfCb);
                BroadcastReceiver r = receiverRef.getAndSet(null);
                if (r != null) {
                    try { app.unregisterReceiver(r); } catch (Throwable ignored) {}
                }
            }
        };
        unregisterRef[0] = unregisterSafe;

        BroadcastReceiver receiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (intent == null || !action.equals(intent.getAction())) return;
                int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
                if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                    Intent confirm = getParcelableIntentExtra(intent, Intent.EXTRA_INTENT);
                    if (confirm == null) {
                        unregisterSafe.run();
                        try { installer.abandonSession(sessionId); } catch (Throwable ignored) {}
                        resultRef.compareAndSet(null, InstallResult.failed("Missing installer confirmation intent"));
                        latch.countDown();
                        return;
                    }
                    MAIN.post(() -> {
                        Activity target = actRef.get();
                        try {
                            if (target != null && !target.isFinishing() && !target.isDestroyed()) {
                                target.startActivity(confirm);
                            } else {
                                confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                                app.startActivity(confirm);
                            }
                            resultRef.compareAndSet(null, InstallResult.launched());
                        } catch (Throwable t) {
                            unregisterSafe.run();
                            try { installer.abandonSession(sessionId); } catch (Throwable ignored) {}
                            String msg = t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName();
                            resultRef.compareAndSet(null, InstallResult.failed("Unable to launch installer UI: " + msg));
                        } finally {
                            latch.countDown();
                        }
                    });
                    return;
                }
                unregisterSafe.run();
                if (status == PackageInstaller.STATUS_SUCCESS) {
                    UpdateHubStore.refreshSnapshotAsync(app);
                    resultRef.compareAndSet(null, InstallResult.launched());
                } else {
                    String msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
                    String err = (msg != null && !msg.trim().isEmpty())
                        ? msg.trim()
                        : ("PackageInstaller status " + status);
                    resultRef.compareAndSet(null, InstallResult.failed(err));
                }
                latch.countDown();
            }
        };
        receiverRef.set(receiver);

        boolean committed = false;
        try {
            IntentFilter filter = new IntentFilter(action);
            registerNotExportedReceiver(app, receiver, filter);

            try (PackageInstaller.Session session = installer.openSession(sessionId)) {
                FileDescriptor inFd = null;
                try {
                    inFd = Os.open(apkFile.getPath(), OsConstants.O_RDONLY | OsConstants.O_NOFOLLOW, 0);
                    FileInputStream fis = new FileInputStream(inFd);
                    inFd = null; /* Ownership transferred to FileInputStream. */
                    long written = 0L;
                    try (InputStream in = new BufferedInputStream(fis, 65536);
                         OutputStream out = session.openWrite("base.apk", 0L, apkSize)) {
                        byte[] buf = new byte[65536];
                        int n;
                        while ((n = in.read(buf)) > 0) {
                            if (cancel != null) cancel.check();
                            written += n;
                            if (written > apkSize) {
                                throw new IOException("Staged APK size changed before install");
                            }
                            out.write(buf, 0, n);
                        }
                        if (written != apkSize) {
                            throw new IOException("Incomplete write to PackageInstaller session");
                        }
                        out.flush();
                        session.fsync(out);
                    }
                } catch (ErrnoException ee) {
                    throw new IOException("Failed to open staged APK: " + ee.getMessage(), ee);
                } finally {
                    if (inFd != null) {
                        try { Os.close(inFd); } catch (Throwable ignored) {}
                    }
                }
                if (cancel != null) cancel.check();

                /* Explicit mutable PendingIntent (setPackage required for Android 14 / API 34+). */
                Intent commitIntent = new Intent(action);
                commitIntent.setPackage(app.getPackageName());
                int piFlags = PendingIntent.FLAG_UPDATE_CURRENT
                    | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0);
                PendingIntent pi = PendingIntent.getBroadcast(app, sessionId, commitIntent, piFlags);

                MAIN.postDelayed(unregisterSafe, RECEIVER_MAX_LIFETIME_MS);
                session.commit(pi.getIntentSender());
                committed = true;
            }

            try {
                latch.await(COMMIT_AWAIT_SECONDS, TimeUnit.SECONDS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }

            InstallResult res = resultRef.get();
            if (res == null) {
                res = InstallResult.launched();
            }
            if (res.launchedInstaller) {
                reportProgress(progress, Stage.INSTALLING, 100, apkSize, apkSize);
            }
            return res;
        } finally {
            if (!committed) {
                unregisterSafe.run();
                try { installer.abandonSession(sessionId); } catch (Throwable ignored) {}
            }
        }
    }

    private static void registerNotExportedReceiver(
            Context app, BroadcastReceiver receiver, IntentFilter filter) {
        if (Build.VERSION.SDK_INT >= 33) {
            app.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiverLegacy(app, receiver, filter);
        }
    }

    @SuppressWarnings("deprecation")
    private static void registerReceiverLegacy(
            Context app, BroadcastReceiver receiver, IntentFilter filter) {
        app.registerReceiver(receiver, filter);
    }

    private static PackageInfo getPackageArchiveInfoCompat(PackageManager pm, String path, int flags) {
        if (pm == null || path == null || path.isEmpty()) return null;
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                return pm.getPackageArchiveInfo(
                    path, PackageManager.PackageInfoFlags.of(flags & 0xFFFFFFFFL));
            }
            return getPackageArchiveInfoLegacy(pm, path, flags);
        } catch (Throwable ignored) {
            return null;
        }
    }

    @SuppressWarnings("deprecation")
    private static PackageInfo getPackageArchiveInfoLegacy(PackageManager pm, String path, int flags) {
        return pm.getPackageArchiveInfo(path, flags);
    }

    private static Intent getParcelableIntentExtra(Intent src, String key) {
        if (src == null) return null;
        if (Build.VERSION.SDK_INT >= 33) {
            return src.getParcelableExtra(key, Intent.class);
        }
        return getParcelableIntentExtraLegacy(src, key);
    }

    @SuppressWarnings("deprecation")
    private static Intent getParcelableIntentExtraLegacy(Intent src, String key) {
        return src.getParcelableExtra(key);
    }

    private static boolean isValidPackageName(String pkg) {
        if (pkg == null || pkg.isEmpty() || pkg.length() > 128) return false;
        String[] parts = pkg.split("\\.", -1);
        if (parts.length < 2) return false;
        for (String seg : parts) {
            if (seg.isEmpty()) return false;
            char first = seg.charAt(0);
            boolean firstOk = (first >= 'A' && first <= 'Z') || (first >= 'a' && first <= 'z');
            if (!firstOk) return false;
            for (int i = 1; i < seg.length(); i++) {
                char c = seg.charAt(i);
                boolean ok = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z')
                    || (c >= '0' && c <= '9') || c == '_';
                if (!ok) return false;
            }
        }
        return true;
    }

    private static byte[] hexToBytes(String hex64) {
        byte[] out = new byte[hex64.length() / 2];
        for (int i = 0; i < out.length; i++) {
            int hi = Character.digit(hex64.charAt(i * 2), 16);
            int lo = Character.digit(hex64.charAt(i * 2 + 1), 16);
            out[i] = (byte) ((hi << 4) | lo);
        }
        return out;
    }

    private static String randomHex8() {
        byte[] b = new byte[8];
        RNG.nextBytes(b);
        StringBuilder sb = new StringBuilder(16);
        for (byte v : b) sb.append(String.format(Locale.US, "%02x", v & 0xff));
        return sb.toString();
    }

    private static void reportProgress(ProgressCallback cb, Stage stage, int pct, long done, long total) {
        if (cb == null) return;
        try {
            cb.onProgress(stage, Math.max(0, Math.min(100, pct)), Math.max(0L, done), Math.max(0L, total));
        } catch (Throwable ignored) {}
    }

    private static void recordMirrorOk(GithubMirrorPolicy.CandidateUrl cand) {
        if (cand.isMirrored() && GithubMirrorPolicy.isPublicGithubMirror(cand.mirrorPrefix)) {
            GithubMirrorPolicy.SHARED_MIRROR_COOLDOWN.recordSuccess(cand.mirrorPrefix);
        }
    }

    private static void recordMirrorFail(GithubMirrorPolicy.CandidateUrl cand) {
        if (cand.isMirrored() && GithubMirrorPolicy.isPublicGithubMirror(cand.mirrorPrefix)) {
            GithubMirrorPolicy.SHARED_MIRROR_COOLDOWN.recordFailure(cand.mirrorPrefix, System.currentTimeMillis());
        }
    }
}
