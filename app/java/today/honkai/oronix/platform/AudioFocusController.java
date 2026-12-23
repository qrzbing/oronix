package today.honkai.oronix.platform;

import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import today.honkai.oronix.I18n;
import today.honkai.oronix.LinuxService;
import today.honkai.oronix.PulseServer;
import today.honkai.oronix.R;
import today.honkai.oronix.S;
import today.honkai.oronix.core.PrefsStore;

/**
 * Coordinates Android {@link AudioFocusRequest}, {@link AudioManager#ACTION_AUDIO_BECOMING_NOISY}
 * soft-mute, and the one-tap restore notification for {@link LinuxService} using
 * {@link AudioFocusLogic}. All state mutations are serialized on the main thread.
 */
public final class AudioFocusController {
    private static final String TAG = "OronixPA";
    private static final int NOTIF_ID_MUTED = 1002;
    private static final int REQ_RESTORE_AUDIO = 2;

    private final Handler main = new Handler(Looper.getMainLooper());
    private AudioFocusLogic logic = new AudioFocusLogic();
    private Service service;
    private String restoreAction = "";
    private AudioManager audioManager;
    private AudioFocusRequest focusRequest;
    private boolean noisyRegistered;
    private boolean noisyNotifShowing;

    private final Runnable abandonTask = () -> {
        if (service != null) apply(logic.onAbandonDebounceElapsed());
    };

    private final AudioManager.OnAudioFocusChangeListener focusListener = focusChange -> {
        if (service == null) return;
        AudioFocusLogic.FocusChange mapped = mapFocusChange(focusChange);
        if (mapped != null) apply(logic.onAudioFocusChange(mapped));
    };

    private final BroadcastReceiver noisyReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (service != null && intent != null
                    && AudioManager.ACTION_AUDIO_BECOMING_NOISY.equals(intent.getAction())) {
                apply(logic.onBecomingNoisy());
            }
        }
    };

    private static AudioFocusLogic.FocusChange mapFocusChange(int focusChange) {
        switch (focusChange) {
            case AudioManager.AUDIOFOCUS_GAIN:
            case AudioManager.AUDIOFOCUS_GAIN_TRANSIENT:
            case AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK:
            case AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE:
                return AudioFocusLogic.FocusChange.GAIN;
            case AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK:
                return AudioFocusLogic.FocusChange.LOSS_TRANSIENT_CAN_DUCK;
            case AudioManager.AUDIOFOCUS_LOSS_TRANSIENT:
                return AudioFocusLogic.FocusChange.LOSS_TRANSIENT;
            case AudioManager.AUDIOFOCUS_LOSS:
                return AudioFocusLogic.FocusChange.LOSS;
            default:
                return null;
        }
    }

    public void attach(Service svc, String restoreAudioAction) {
        this.service = svc;
        this.restoreAction = restoreAudioAction != null ? restoreAudioAction : "";
        this.audioManager = (AudioManager) svc.getSystemService(Context.AUDIO_SERVICE);
        this.logic = new AudioFocusLogic(PrefsStore.getAudioFocusPolicy(svc));
        PulseServer.setActiveStreamsListener(active -> main.post(() -> {
            if (service == svc) apply(logic.onActiveStreamsChanged(active));
        }));
        if (PulseServer.hasActiveStreams()) {
            main.post(() -> {
                if (service == svc) apply(logic.onActiveStreamsChanged(true));
            });
        }
    }

    public void onPolicyChanged() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post(this::onPolicyChanged);
            return;
        }
        if (service == null) return;
        apply(logic.onPolicyChanged(PrefsStore.getAudioFocusPolicy(service)));
    }

    public void onUserRestoreAudio() {
        if (service == null) return;
        apply(logic.onUserRestoreAudio());
        cancelNoisyNotification(service);
    }

    public void refreshLocale() {
        if (service != null && noisyNotifShowing) {
            postNoisyNotification(service);
        }
    }

    public void detach() {
        PulseServer.setActiveStreamsListener(null);
        main.removeCallbacks(abandonTask);
        apply(logic.reset());
        service = null;
        audioManager = null;
        focusRequest = null;
    }

    private void apply(AudioFocusLogic.Decision d) {
        if (d == null) return;
        if (d.cancelAbandon) main.removeCallbacks(abandonTask);
        if (d.scheduleAbandon) {
            main.removeCallbacks(abandonTask);
            main.postDelayed(abandonTask, AudioFocusLogic.ABANDON_DEBOUNCE_MS);
        }
        if (d.abandonFocusNow) abandonFocus();
        syncNoisyReceiver(d.listenNoisy);
        if (d.requestFocus) {
            int res = requestFocus();
            AudioFocusLogic.Decision after = logic.onFocusRequestResult(
                res == AudioManager.AUDIOFOCUS_REQUEST_GRANTED,
                res == AudioManager.AUDIOFOCUS_REQUEST_DELAYED);
            if (after.abandonFocusNow) abandonFocus();
            d = after;
        }
        PulseServer.setHostGain(d.targetGain);
        syncNoisyNotification(d.showNoisyNotif);
    }

    private AudioFocusRequest ensureFocusRequest() {
        if (focusRequest == null) {
            AudioAttributes attrs = new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build();
            focusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(attrs)
                .setWillPauseWhenDucked(false)
                .setAcceptsDelayedFocusGain(true)
                .setOnAudioFocusChangeListener(focusListener, main)
                .build();
        }
        return focusRequest;
    }

    private int requestFocus() {
        AudioManager am = audioManager;
        if (am == null) return AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
        try {
            return am.requestAudioFocus(ensureFocusRequest());
        } catch (Throwable t) {
            Log.w(TAG, "requestAudioFocus failed: " + t.getMessage());
            return AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
        }
    }

    private void abandonFocus() {
        AudioManager am = audioManager;
        AudioFocusRequest req = focusRequest;
        if (am == null || req == null) return;
        try {
            am.abandonAudioFocusRequest(req);
        } catch (Throwable t) {
            Log.w(TAG, "abandonAudioFocusRequest failed: " + t.getMessage());
        }
    }

    private void syncNoisyReceiver(boolean want) {
        Service svc = service;
        if (want) {
            if (noisyRegistered || svc == null) return;
            IntentFilter filter = new IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY);
            try {
                if (Build.VERSION.SDK_INT >= 33) {
                    svc.registerReceiver(noisyReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
                } else {
                    registerReceiverLegacy(svc, noisyReceiver, filter);
                }
                noisyRegistered = true;
            } catch (Throwable t) {
                Log.w(TAG, "registerReceiver(BECOMING_NOISY) failed: " + t.getMessage());
            }
        } else if (noisyRegistered) {
            noisyRegistered = false;
            if (svc != null) {
                try { svc.unregisterReceiver(noisyReceiver); } catch (Throwable ignored) {}
            }
        }
    }

    @SuppressWarnings("UnspecifiedRegisterReceiverFlag")
    private static void registerReceiverLegacy(Context ctx, BroadcastReceiver r, IntentFilter f) {
        ctx.registerReceiver(r, f);
    }

    private void syncNoisyNotification(boolean want) {
        Service svc = service;
        if (want) {
            if (svc != null && !noisyNotifShowing) {
                postNoisyNotification(svc);
            }
        } else if (noisyNotifShowing) {
            cancelNoisyNotification(svc);
        }
    }

    private void cancelNoisyNotification(Service svc) {
        noisyNotifShowing = false;
        if (svc == null) return;
        try {
            NotificationManager nm = (NotificationManager) svc.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.cancel(NOTIF_ID_MUTED);
        } catch (Throwable ignored) {}
    }

    private void postNoisyNotification(Service svc) {
        try {
            NotificationManager nm = (NotificationManager) svc.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            WakeLockController.refreshChannel(svc);
            Intent restoreIntent = new Intent(svc, LinuxService.class).setAction(restoreAction);
            PendingIntent restorePi = PendingIntent.getService(
                svc, REQ_RESTORE_AUDIO, restoreIntent,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
            Notification notif = new Notification.Builder(svc, WakeLockController.CHANNEL_ID)
                .setContentTitle(I18n.t(S.svc_notif_audio_muted_title))
                .setContentText(I18n.t(S.svc_notif_audio_muted_text))
                .setSmallIcon(R.drawable.ic_terminal)
                .setContentIntent(restorePi)
                .addAction(new Notification.Action.Builder(null, I18n.t(S.svc_notif_audio_restore), restorePi).build())
                .setAutoCancel(true)
                .setOnlyAlertOnce(true)
                .build();
            nm.notify(NOTIF_ID_MUTED, notif);
            noisyNotifShowing = true;
        } catch (Throwable t) {
            Log.w(TAG, "postNoisyNotification failed: " + t.getMessage());
        }
    }
}
