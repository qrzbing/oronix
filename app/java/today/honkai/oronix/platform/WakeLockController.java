package today.honkai.oronix.platform;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;
import java.util.List;
import java.util.function.IntSupplier;
import java.util.function.Supplier;
import today.honkai.oronix.I18n;
import today.honkai.oronix.LinuxService;
import today.honkai.oronix.MainActivity;
import today.honkai.oronix.R;
import today.honkai.oronix.S;
import today.honkai.oronix.core.PrefsStore;

/**
 * Manages CPU/Wi-Fi WakeLock acquisition and release, hold-time telemetry, periodic compute-health
 * telemetry sampling, and the foreground {@link LinuxService} notification state.
 */
public final class WakeLockController {
    private static final String TAG = "Oronix";
    public static final String CHANNEL_ID = "oronix_session";
    static final int NOTIF_ID = 1001;
    private static final int REQ_DISABLE_USB = 5;
    private static final long TELEMETRY_TICK_MS = 4000L;

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static volatile boolean wakeLockHeld;
    private static volatile long acquiredAtElapsedMs;
    private static volatile long accumulatedHoldMs;
    private static volatile boolean telemetryScheduled;
    private static volatile Supplier<Context> activeCtxSupplier;
    private static volatile IntSupplier runningCountSupplier;
    private static AudioFocusLogic.FgsMode lastFgsMode;

    private static final Runnable TELEMETRY_TICK = new Runnable() {
        @Override public void run() {
            Supplier<Context> ctxSup = activeCtxSupplier;
            IntSupplier cntSup = runningCountSupplier;
            Context ctx = ctxSup != null ? ctxSup.get() : null;
            if (ctx == null || cntSup == null || cntSup.getAsInt() <= 0) {
                telemetryScheduled = false;
                return;
            }
            ReliabilityMonitor.sampleIfStaleAsync(ctx);
            ReliabilityMonitor.sampleComputeHealth(ctx);
            MAIN.postDelayed(this, TELEMETRY_TICK_MS);
        }
    };

    private final Object guard = new Object();
    private PowerManager.WakeLock cpuWakeLock;
    private WifiManager.WifiLock wifiWakeLock;

    @SuppressWarnings("deprecation")
    private static int wifiLockMode() {
        return Build.VERSION.SDK_INT >= 34
            ? WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            : WifiManager.WIFI_MODE_FULL_HIGH_PERF;
    }

    public static boolean isCpuWakeLockHeld() {
        return wakeLockHeld;
    }

    static long currentHoldTimeMs() {
        long start = acquiredAtElapsedMs;
        return (wakeLockHeld && start > 0L) ? Math.max(0L, SystemClock.elapsedRealtime() - start) : 0L;
    }

    static long totalHoldTimeMs() {
        return accumulatedHoldMs + currentHoldTimeMs();
    }

    public static void clearHeldWhenNoService() {
        recordReleasedTelemetry();
    }

    private static void recordAcquiredTelemetry() {
        if (!wakeLockHeld) {
            acquiredAtElapsedMs = SystemClock.elapsedRealtime();
            wakeLockHeld = true;
        }
    }

    private static void recordReleasedTelemetry() {
        long start = acquiredAtElapsedMs;
        if (wakeLockHeld && start > 0L) {
            accumulatedHoldMs += Math.max(0L, SystemClock.elapsedRealtime() - start);
        }
        acquiredAtElapsedMs = 0L;
        wakeLockHeld = false;
    }

    public static void syncTelemetrySampler(Supplier<Context> ctxSupplier, IntSupplier countSupplier) {
        activeCtxSupplier = ctxSupplier;
        runningCountSupplier = countSupplier;
        if (Looper.myLooper() != Looper.getMainLooper()) {
            MAIN.post(() -> syncTelemetrySampler(ctxSupplier, countSupplier));
            return;
        }
        if (ctxSupplier != null && ctxSupplier.get() != null
                && countSupplier != null && countSupplier.getAsInt() > 0) {
            if (!telemetryScheduled) {
                telemetryScheduled = true;
                MAIN.removeCallbacks(TELEMETRY_TICK);
                MAIN.postDelayed(TELEMETRY_TICK, TELEMETRY_TICK_MS);
            }
        } else {
            telemetryScheduled = false;
            MAIN.removeCallbacks(TELEMETRY_TICK);
        }
    }

    public void sync(Context ctx, boolean hasRunningSessions) {
        boolean want = ctx != null && PrefsStore.isKeepCpuAwakeEnabled(ctx) && hasRunningSessions;
        synchronized (guard) {
            if (want) {
                try {
                    if (cpuWakeLock == null) {
                        PowerManager pm = (PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
                        if (pm != null) {
                            cpuWakeLock = pm.newWakeLock(
                                PowerManager.PARTIAL_WAKE_LOCK, "today.honkai.oronix:LinuxCompute");
                            cpuWakeLock.setReferenceCounted(false);
                        }
                    }
                    if (cpuWakeLock != null && !cpuWakeLock.isHeld()) {
                        cpuWakeLock.acquire();
                    }
                    if (cpuWakeLock != null && cpuWakeLock.isHeld()) recordAcquiredTelemetry();
                    else recordReleasedTelemetry();
                } catch (Throwable t) {
                    Log.w(TAG, "Failed to acquire CPU wake lock: " + t.getMessage());
                    if (cpuWakeLock != null && cpuWakeLock.isHeld()) recordAcquiredTelemetry();
                    else recordReleasedTelemetry();
                }
                try {
                    if (wifiWakeLock == null) {
                        Context appCtx = ctx.getApplicationContext();
                        WifiManager wm = appCtx != null
                            ? (WifiManager) appCtx.getSystemService(Context.WIFI_SERVICE) : null;
                        if (wm != null) {
                            wifiWakeLock = wm.createWifiLock(
                                wifiLockMode(), "today.honkai.oronix:LinuxWifi");
                            wifiWakeLock.setReferenceCounted(false);
                        }
                    }
                    if (wifiWakeLock != null && !wifiWakeLock.isHeld()) {
                        wifiWakeLock.acquire();
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "Failed to acquire Wi-Fi lock: " + t.getMessage());
                }
            } else {
                releaseLocked();
            }
        }
    }

    public void releaseAndClear() {
        synchronized (guard) {
            releaseLocked();
            cpuWakeLock = null;
            wifiWakeLock = null;
        }
    }

    private void releaseLocked() {
        try {
            if (cpuWakeLock != null && cpuWakeLock.isHeld()) {
                cpuWakeLock.release();
            }
        } catch (Throwable t) {
            Log.w(TAG, "Failed to release CPU wake lock: " + t.getMessage());
        } finally {
            recordReleasedTelemetry();
        }
        try {
            if (wifiWakeLock != null && wifiWakeLock.isHeld()) {
                wifiWakeLock.release();
            }
        } catch (Throwable t) {
            Log.w(TAG, "Failed to release Wi-Fi lock: " + t.getMessage());
        }
    }

    public static void refreshChannel(Context ctx) {
        try {
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) {
                nm.createNotificationChannel(new NotificationChannel(
                    CHANNEL_ID, I18n.t(S.svc_notif_channel), NotificationManager.IMPORTANCE_LOW));
            }
        } catch (Throwable ignored) {}
    }

    public static void resetForegroundState() {
        lastFgsMode = null;
    }

    private static Notification buildForegroundNotification(Service svc, List<String> runningLabels,
                                                            String stopAllAction, String disableMicAction,
                                                            boolean showMicActive, boolean micRecording,
                                                            String disableUsbAction, boolean showUsbActive,
                                                            int usbAuthCount) {
        String text;
        boolean hasSessions = runningLabels != null && !runningLabels.isEmpty();
        if (!hasSessions) {
            text = I18n.t(S.svc_notif_preparing);
        } else if (runningLabels.size() == 1) {
            text = I18n.t(S.svc_notif_one_running, runningLabels.get(0));
        } else {
            StringBuilder names = new StringBuilder();
            for (int i = 0; i < runningLabels.size(); i++) {
                if (i > 0) names.append(", ");
                names.append(runningLabels.get(i));
            }
            text = I18n.t(S.svc_notif_multi_running, runningLabels.size(), names.toString());
        }
        if (wakeLockHeld && hasSessions) {
            text = text + " · " + I18n.t(S.svc_notif_cpu_awake);
        }
        if (showMicActive && hasSessions) {
            text = text + " · " + I18n.t(micRecording ? S.svc_notif_mic_recording : S.svc_notif_mic_ready);
        }
        if (showUsbActive && hasSessions) {
            String usbText = usbAuthCount > 0
                ? I18n.p(S.svc_notif_usb_devices_one, S.svc_notif_usb_devices_other, usbAuthCount)
                : I18n.t(S.svc_notif_usb_active);
            text = text + " · " + usbText;
        }

        Intent openIntent = new Intent(svc, MainActivity.class);
        PendingIntent openPi = PendingIntent.getActivity(
            svc, 0, openIntent, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        Intent stopIntent = new Intent(svc, LinuxService.class);
        stopIntent.setAction(stopAllAction);
        PendingIntent stopPi = PendingIntent.getService(
            svc, 1, stopIntent, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        Notification.Builder nb = new Notification.Builder(svc, CHANNEL_ID)
            .setContentTitle(I18n.t(S.svc_notif_title))
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_terminal)
            .setContentIntent(openPi)
            .addAction(new Notification.Action.Builder(null, I18n.t(S.svc_notif_stop_all), stopPi).build())
            .setOngoing(true)
            .setOnlyAlertOnce(true);

        if (showMicActive && disableMicAction != null) {
            Intent micOffIntent = new Intent(svc, LinuxService.class);
            micOffIntent.setAction(disableMicAction);
            PendingIntent micOffPi = PendingIntent.getService(
                svc, 2, micOffIntent, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
            nb.addAction(new Notification.Action.Builder(
                null, I18n.t(S.svc_notif_mic_disable), micOffPi).build());
        }
        if (showUsbActive && hasSessions && disableUsbAction != null) {
            Intent usbOffIntent = new Intent(svc, LinuxService.class);
            usbOffIntent.setAction(disableUsbAction);
            PendingIntent usbOffPi = PendingIntent.getService(
                svc, REQ_DISABLE_USB, usbOffIntent,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
            nb.addAction(new Notification.Action.Builder(
                null, I18n.t(S.svc_notif_usb_disable), usbOffPi).build());
        }
        return nb.build();
    }

    @SuppressWarnings("deprecation")
    private static void startForegroundForMode(Service svc, Notification notif, AudioFocusLogic.FgsMode mode) {
        if (mode == AudioFocusLogic.FgsMode.SPECIAL_USE_AND_MICROPHONE && Build.VERSION.SDK_INT >= 34) {
            svc.startForeground(NOTIF_ID, notif,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                    | ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
        } else if (mode == AudioFocusLogic.FgsMode.SPECIAL_USE && Build.VERSION.SDK_INT >= 34) {
            svc.startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else if (mode == AudioFocusLogic.FgsMode.MICROPHONE && Build.VERSION.SDK_INT >= 30) {
            svc.startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
        } else if (mode == AudioFocusLogic.FgsMode.NONE && Build.VERSION.SDK_INT >= 30) {
            svc.startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_NONE);
        } else {
            svc.startForeground(NOTIF_ID, notif);
        }
    }

    /**
     * Updates the foreground notification and least-privilege FGS type.
     *
     * @return {@code true} if the requested microphone FGS capability is active (or mic is disabled),
     *         {@code false} if Android rejected {@code FOREGROUND_SERVICE_TYPE_MICROPHONE} with a
     *         {@link SecurityException} and the service fell back to non-microphone FGS.
     */
    public static boolean updateForegroundNotification(Service svc, List<String> runningLabels,
                                                       String stopAllAction, String disableMicAction,
                                                       boolean micEffective, boolean micRecording,
                                                       String disableUsbAction, boolean showUsbActive,
                                                       int usbAuthCount, boolean forceStartForeground) {
        if (svc == null) return !micEffective;
        refreshChannel(svc);
        AudioFocusLogic.FgsMode desired = AudioFocusLogic.desiredFgsMode(Build.VERSION.SDK_INT, micEffective);
        Notification notif = buildForegroundNotification(
            svc, runningLabels, stopAllAction, disableMicAction, micEffective, micRecording,
            disableUsbAction, showUsbActive, usbAuthCount);

        if (!forceStartForeground
                && AudioFocusLogic.shouldRefreshViaNotify(lastFgsMode != null, lastFgsMode, desired)) {
            NotificationManager nm = (NotificationManager) svc.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) {
                nm.notify(NOTIF_ID, notif);
                return true;
            }
        }

        try {
            startForegroundForMode(svc, notif, desired);
            lastFgsMode = desired;
            return true;
        } catch (SecurityException e) {
            if (!desired.includesMicrophone()) throw e;
            Log.w(TAG, "startForeground(MICROPHONE) deferred, falling back to non-mic FGS: "
                + e.getMessage());
            AudioFocusLogic.FgsMode fallback = AudioFocusLogic.fallbackFgsMode(Build.VERSION.SDK_INT);
            Notification fbNotif = buildForegroundNotification(
                svc, runningLabels, stopAllAction, null, false, false,
                disableUsbAction, showUsbActive, usbAuthCount);
            startForegroundForMode(svc, fbNotif, fallback);
            lastFgsMode = fallback;
            return false;
        }
    }
}
