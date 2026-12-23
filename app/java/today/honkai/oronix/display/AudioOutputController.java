package today.honkai.oronix.display;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioDeviceCallback;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import today.honkai.oronix.I18n;
import today.honkai.oronix.PulseServer;
import today.honkai.oronix.S;
import today.honkai.oronix.WaylandServer;
import today.honkai.oronix.core.AppLogStore;
import today.honkai.oronix.core.PrefsStore;

/**
 * Coordinates Android AudioManager output enumeration, hotplug debouncing,
 * stable-key device preference resolution, PulseServer routing updates, and
 * post-switch AAudio route verification.
 */
public final class AudioOutputController {
    private static final String TAG = "Oronix";
    private static final long HOTPLUG_DEBOUNCE_MS = 180L;
    private static final long VERIFY_DELAY_1_MS = 150L;
    private static final long VERIFY_DELAY_2_MS = 500L;

    private static final AudioAttributes MEDIA_ATTRS = new AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
        .build();

    public interface AudioOutputListener {
        void onAudioOutputStateChanged();
    }

    private static final class DeviceQuery {
        final List<AudioOutputLogic.DeviceSpec> filtered;
        final List<AudioOutputLogic.DeviceSpec> allSinks;

        DeviceQuery(List<AudioOutputLogic.DeviceSpec> filtered, List<AudioOutputLogic.DeviceSpec> allSinks) {
            this.filtered = filtered;
            this.allSinks = allSinks;
        }
    }

    private static final AudioOutputController INSTANCE = new AudioOutputController();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private final CopyOnWriteArrayList<AudioOutputListener> listeners = new CopyOnWriteArrayList<>();
    /* Disjoint leaf locks: stateLock guards cached snapshots; pushLock serializes native device pushes. */
    private final Object stateLock = new Object();
    private final Object pushLock = new Object();
    private final AtomicLong prefWriteSeq = new AtomicLong();

    private volatile Context appCtx;
    private volatile AudioManager audioManager;
    private boolean callbackRegistered = false;
    private boolean lastObservedPulseRunning = false;
    private volatile boolean initialized = false;

    private volatile List<AudioOutputLogic.DeviceSpec> availableDevices = Collections.emptyList();
    private volatile List<AudioOutputLogic.DeviceSpec> allSinkDevices = Collections.emptyList();
    private volatile AudioOutputLogic.SavedPreference savedPref = AudioOutputLogic.SavedPreference.auto();
    private volatile AudioOutputLogic.RouteSnapshot routeSnapshot = AudioOutputLogic.RouteSnapshot.EMPTY;
    private volatile AudioOutputLogic.ResolutionResult resolution = new AudioOutputLogic.ResolutionResult(
        AudioOutputLogic.DEVICE_ID_AUTO, AudioOutputLogic.STATUS_AUTO, null, null, false, false);

    private int lastAppliedDeviceId = Integer.MIN_VALUE;
    private String lastLoggedRouteKey = "";

    private final Runnable hotplugDebounceTask = () -> refreshInternal(null, true, false, true);
    private final Runnable verifyRouteTask1 = this::runRouteVerification;
    private final Runnable verifyRouteTask2 = this::runRouteVerification;

    private final AudioDeviceCallback audioDeviceCallback = new AudioDeviceCallback() {
        @Override
        public void onAudioDevicesAdded(AudioDeviceInfo[] addedDevices) {
            if (hasAnySink(addedDevices)) {
                scheduleHotplugRefresh();
            }
        }

        @Override
        public void onAudioDevicesRemoved(AudioDeviceInfo[] removedDevices) {
            if (hasAnySink(removedDevices)) {
                scheduleHotplugRefresh();
            }
        }
    };

    private AudioOutputController() {}

    public static AudioOutputController getInstance() { return INSTANCE; }

    private static boolean hasAnySink(AudioDeviceInfo[] infos) {
        if (infos == null || infos.length == 0) return false;
        for (AudioDeviceInfo info : infos) {
            if (info != null && info.isSink()) return true;
        }
        return false;
    }

    private void ensureContext(Context ctx) {
        if (ctx != null) {
            Context a = ctx.getApplicationContext();
            appCtx = a != null ? a : ctx;
        } else if (appCtx == null) {
            appCtx = WaylandServer.appContext();
        }
        Context c = appCtx;
        if (audioManager == null && c != null) {
            audioManager = (AudioManager) c.getSystemService(Context.AUDIO_SERVICE);
        }
    }

    private void scheduleHotplugRefresh() {
        MAIN.removeCallbacks(hotplugDebounceTask);
        MAIN.postDelayed(hotplugDebounceTask, HOTPLUG_DEBOUNCE_MS);
    }

    private void cancelPendingHotplug() {
        MAIN.removeCallbacks(hotplugDebounceTask);
    }

    private void cancelPendingVerifications() {
        MAIN.removeCallbacks(verifyRouteTask1);
        MAIN.removeCallbacks(verifyRouteTask2);
    }

    private void scheduleRouteVerifications() {
        cancelPendingVerifications();
        MAIN.postDelayed(verifyRouteTask1, VERIFY_DELAY_1_MS);
        MAIN.postDelayed(verifyRouteTask2, VERIFY_DELAY_2_MS);
    }

    private void runRouteVerification() {
        if (!PulseServer.isRunning()) return;
        refreshInternal(null, false, false, false);
    }

    private void syncAudioCallback() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            MAIN.post(this::syncAudioCallback);
            return;
        }
        ensureContext(null);
        AudioManager am = audioManager;
        boolean need = !listeners.isEmpty() || PulseServer.isRunning();
        if (need && !callbackRegistered && am != null) {
            try {
                am.registerAudioDeviceCallback(audioDeviceCallback, MAIN);
                callbackRegistered = true;
            } catch (Throwable t) {
                Log.w(TAG, "registerAudioDeviceCallback failed: " + t);
            }
        } else if (!need && callbackRegistered && am != null) {
            callbackRegistered = false;
            cancelPendingHotplug();
            cancelPendingVerifications();
            try {
                am.unregisterAudioDeviceCallback(audioDeviceCallback);
            } catch (Throwable ignored) {}
        }
    }

    private void notifyListeners() {
        if (listeners.isEmpty()) return;
        if (Looper.myLooper() != Looper.getMainLooper()) {
            MAIN.post(this::notifyListeners);
            return;
        }
        for (AudioOutputListener l : listeners) {
            try {
                l.onAudioOutputStateChanged();
            } catch (Throwable ignored) {}
        }
    }

    void ensureMonitoring(Context ctx) {
        ensureContext(ctx);
        refreshInternal(ctx, true, false, false);
        syncAudioCallback();
    }

    public void addListener(Context ctx, AudioOutputListener l) {
        if (l == null) return;
        ensureContext(ctx);
        listeners.addIfAbsent(l);
        refreshStateSilent(ctx, true);
        syncAudioCallback();
    }

    public void removeListener(AudioOutputListener l) {
        if (l == null) return;
        listeners.remove(l);
        syncAudioCallback();
    }

    /**
     * Reads persisted preference and current AudioManager devices synchronously and
     * pushes the resolved target device ID to native pabridge before nativeStart().
     */
    public int syncAndResolveDeviceId(Context ctx) {
        ensureContext(ctx);
        cancelPendingHotplug();
        long seq = prefWriteSeq.get();
        Context c = appCtx;
        AudioOutputLogic.SavedPreference pref = c != null
            ? PrefsStore.getAudioOutputPref(c) : savedPref;
        DeviceQuery dq = queryAudioDevices();
        AudioOutputLogic.RouteSnapshot snap = AudioOutputLogic.RouteSnapshot.EMPTY;
        AudioOutputLogic.ResolutionResult res = AudioOutputLogic.resolve(pref, dq.filtered, snap);
        int appliedId;
        boolean appliedHere = false;
        synchronized (pushLock) {
            if (prefWriteSeq.get() == seq) {
                appliedId = Math.max(0, res.targetDeviceId);
                lastAppliedDeviceId = appliedId;
                PulseServer.setOutputDeviceId(appliedId);
                appliedHere = true;
            } else {
                appliedId = Math.max(0, lastAppliedDeviceId);
            }
        }
        if (appliedHere) {
            synchronized (stateLock) {
                if (prefWriteSeq.get() == seq) {
                    availableDevices = dq.filtered;
                    allSinkDevices = dq.allSinks;
                    savedPref = pref;
                    routeSnapshot = snap;
                    resolution = res;
                    lastObservedPulseRunning = PulseServer.isRunning();
                    initialized = true;
                }
            }
            maybeLogRouteState(pref, res, snap, dq.allSinks, true);
        }
        return appliedId;
    }

    public void onPulseServerStateChanged(Context ctx, boolean running) {
        ensureContext(ctx);
        MAIN.post(() -> {
            boolean live = PulseServer.isRunning();
            if (!live) {
                cancelPendingVerifications();
            }
            syncAudioCallback();
            refreshInternal(appCtx, live, false, false);
        });
    }

    public void selectAuto(Context ctx) {
        ensureContext(ctx);
        cancelPendingHotplug();
        AudioOutputLogic.SavedPreference pref = AudioOutputLogic.SavedPreference.auto();
        Context c = appCtx;
        if (c != null) {
            PrefsStore.setAudioOutputPref(c, pref);
        }
        prefWriteSeq.incrementAndGet();
        applySelection(pref);
    }

    public void selectDevice(Context ctx, AudioOutputLogic.DeviceSpec spec) {
        if (spec == null) {
            selectAuto(ctx);
            return;
        }
        ensureContext(ctx);
        cancelPendingHotplug();
        AudioOutputLogic.SavedPreference pref =
            AudioOutputLogic.SavedPreference.forDevice(spec, devicePrimaryLabel(spec));
        Context c = appCtx;
        if (c != null) {
            PrefsStore.setAudioOutputPref(c, pref);
        }
        prefWriteSeq.incrementAndGet();
        applySelection(pref);
    }

    private void applySelection(AudioOutputLogic.SavedPreference pref) {
        DeviceQuery dq = queryAudioDevices();
        AudioOutputLogic.ResolutionResult prelim =
            AudioOutputLogic.resolve(pref, dq.filtered, AudioOutputLogic.RouteSnapshot.EMPTY);
        applyDeviceIdToPulse(prelim.targetDeviceId, true, -1L);
        boolean running = PulseServer.isRunning();
        AudioOutputLogic.RouteSnapshot snap = running
            ? PulseServer.getRouteSnapshot() : AudioOutputLogic.RouteSnapshot.EMPTY;
        AudioOutputLogic.ResolutionResult res = AudioOutputLogic.resolve(pref, dq.filtered, snap);
        synchronized (stateLock) {
            availableDevices = dq.filtered;
            allSinkDevices = dq.allSinks;
            savedPref = pref;
            routeSnapshot = snap;
            resolution = res;
            lastObservedPulseRunning = running;
            initialized = true;
        }
        maybeLogRouteState(pref, res, snap, dq.allSinks, true);
        notifyListeners();
    }

    public void refreshNow(Context ctx) {
        ensureContext(ctx);
        cancelPendingHotplug();
        refreshInternal(ctx, true, false, false);
    }

    private void refreshStateSilent(Context ctx, boolean pushIfNeeded) {
        ensureContext(ctx);
        long seq = prefWriteSeq.get();
        Context c = appCtx;
        AudioOutputLogic.SavedPreference pref = c != null
            ? PrefsStore.getAudioOutputPref(c) : savedPref;
        DeviceQuery dq = queryAudioDevices();
        AudioOutputLogic.ResolutionResult prelim =
            AudioOutputLogic.resolve(pref, dq.filtered, AudioOutputLogic.RouteSnapshot.EMPTY);
        if (pushIfNeeded) {
            applyDeviceIdToPulse(prelim.targetDeviceId, false, seq);
        }
        boolean running = PulseServer.isRunning();
        AudioOutputLogic.RouteSnapshot snap = running
            ? PulseServer.getRouteSnapshot() : AudioOutputLogic.RouteSnapshot.EMPTY;
        AudioOutputLogic.ResolutionResult res = AudioOutputLogic.resolve(pref, dq.filtered, snap);
        if (prefWriteSeq.get() != seq) return;
        synchronized (stateLock) {
            if (prefWriteSeq.get() != seq) return;
            availableDevices = dq.filtered;
            allSinkDevices = dq.allSinks;
            savedPref = pref;
            routeSnapshot = snap;
            resolution = res;
            lastObservedPulseRunning = running;
            initialized = true;
        }
        maybeLogRouteState(pref, res, snap, dq.allSinks, false);
    }

    private void refreshInternal(Context ctx, boolean pushIfNeeded,
                                 boolean forceNotify, boolean fromHotplug) {
        ensureContext(ctx);
        long seq = prefWriteSeq.get();
        Context c = appCtx;
        AudioOutputLogic.SavedPreference pref = c != null
            ? PrefsStore.getAudioOutputPref(c) : savedPref;
        DeviceQuery dq = queryAudioDevices();
        AudioOutputLogic.ResolutionResult prelim =
            AudioOutputLogic.resolve(pref, dq.filtered, AudioOutputLogic.RouteSnapshot.EMPTY);
        boolean pushed = pushIfNeeded && applyDeviceIdToPulse(prelim.targetDeviceId, false, seq);
        boolean running = PulseServer.isRunning();
        AudioOutputLogic.RouteSnapshot snap = running
            ? PulseServer.getRouteSnapshot() : AudioOutputLogic.RouteSnapshot.EMPTY;
        AudioOutputLogic.ResolutionResult res = AudioOutputLogic.resolve(pref, dq.filtered, snap);
        if (prefWriteSeq.get() != seq) return;

        boolean devicesChanged;
        boolean stateChanged;
        synchronized (stateLock) {
            if (prefWriteSeq.get() != seq) return;
            devicesChanged = !deviceListEquals(availableDevices, dq.filtered);
            stateChanged = devicesChanged
                || !savedPref.equals(pref)
                || !routeSnapshot.equals(snap)
                || !resolutionEquals(resolution, res)
                || lastObservedPulseRunning != running
                || !initialized;
            availableDevices = dq.filtered;
            allSinkDevices = dq.allSinks;
            savedPref = pref;
            routeSnapshot = snap;
            resolution = res;
            lastObservedPulseRunning = running;
            initialized = true;
        }

        if (!pushed && fromHotplug && devicesChanged && running) {
            /* Hotplug can cause Android to disconnect/reroute active streams even when targetId is unchanged. */
            scheduleRouteVerifications();
        }
        maybeLogRouteState(pref, res, snap, dq.allSinks, false);
        if (stateChanged || forceNotify) {
            notifyListeners();
        }
    }

    private boolean applyDeviceIdToPulse(int targetDeviceId, boolean forcePush, long expectedPrefSeq) {
        int norm = Math.max(0, targetDeviceId);
        boolean pushed;
        synchronized (pushLock) {
            if (expectedPrefSeq >= 0L && prefWriteSeq.get() != expectedPrefSeq) {
                return false;
            }
            pushed = forcePush || norm != lastAppliedDeviceId;
            if (pushed) {
                lastAppliedDeviceId = norm;
                PulseServer.setOutputDeviceId(norm);
            }
        }
        if (!pushed) return false;
        if (PulseServer.isRunning()) {
            scheduleRouteVerifications();
        }
        return true;
    }

    private DeviceQuery queryAudioDevices() {
        AudioManager am = audioManager;
        if (am == null) {
            return new DeviceQuery(Collections.emptyList(), Collections.emptyList());
        }
        AudioDeviceInfo[] infos = null;
        try {
            infos = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS);
        } catch (Throwable t) {
            Log.w(TAG, "AudioManager.getDevices failed: " + t);
        }
        if (infos == null || infos.length == 0) {
            return new DeviceQuery(Collections.emptyList(), Collections.emptyList());
        }

        List<AudioOutputLogic.DeviceSpec> raw = new ArrayList<>(infos.length);
        for (AudioDeviceInfo info : infos) {
            if (info == null || !info.isSink()) continue;
            int id = info.getId();
            if (id <= 0) continue;
            int type = info.getType();
            CharSequence pn = info.getProductName();
            String productName = pn != null ? pn.toString() : "";
            String address = "";
            try {
                String a = info.getAddress();
                if (a != null) address = a;
            } catch (Throwable ignored) {}
            raw.add(new AudioOutputLogic.DeviceSpec(id, type, productName, address, true));
        }

        Set<Integer> activeSystemMediaIds = null;
        if (Build.VERSION.SDK_INT >= 33) {
            try {
                List<AudioDeviceInfo> routed = am.getAudioDevicesForAttributes(MEDIA_ATTRS);
                if (routed != null && !routed.isEmpty()) {
                    activeSystemMediaIds = new HashSet<>(routed.size());
                    for (AudioDeviceInfo d : routed) {
                        if (d != null && d.isSink() && d.getId() > 0) {
                            activeSystemMediaIds.add(d.getId());
                        }
                    }
                }
            } catch (Throwable ignored) {}
        }

        List<AudioOutputLogic.DeviceSpec> filtered =
            AudioOutputLogic.filterAndSortDevices(raw, activeSystemMediaIds);
        List<AudioOutputLogic.DeviceSpec> allSinks = raw.isEmpty()
            ? Collections.emptyList() : Collections.unmodifiableList(raw);
        return new DeviceQuery(filtered, allSinks);
    }

    private static boolean deviceListEquals(List<AudioOutputLogic.DeviceSpec> a,
                                            List<AudioOutputLogic.DeviceSpec> b) {
        if (a == b) return true;
        if (a == null || b == null || a.size() != b.size()) return false;
        for (int i = 0; i < a.size(); i++) {
            AudioOutputLogic.DeviceSpec x = a.get(i);
            AudioOutputLogic.DeviceSpec y = b.get(i);
            if (x.id != y.id || x.type != y.type || x.isSink != y.isSink
                    || !x.stableKey.equals(y.stableKey)
                    || !x.productName.equals(y.productName)
                    || !x.address.equals(y.address)) {
                return false;
            }
        }
        return true;
    }

    private static boolean resolutionEquals(AudioOutputLogic.ResolutionResult a,
                                            AudioOutputLogic.ResolutionResult b) {
        if (a == b) return true;
        if (a == null || b == null) return false;
        int aMatch = a.matchedDevice != null ? a.matchedDevice.id : 0;
        int bMatch = b.matchedDevice != null ? b.matchedDevice.id : 0;
        int aActual = a.actualDevice != null ? a.actualDevice.id : 0;
        int bActual = b.actualDevice != null ? b.actualDevice.id : 0;
        return a.targetDeviceId == b.targetDeviceId
            && a.status == b.status
            && aMatch == bMatch
            && aActual == bActual
            && a.hasActiveStreams == b.hasActiveStreams
            && a.routeOverridden == b.routeOverridden;
    }

    private void maybeLogRouteState(AudioOutputLogic.SavedPreference pref,
                                    AudioOutputLogic.ResolutionResult res,
                                    AudioOutputLogic.RouteSnapshot snap,
                                    List<AudioOutputLogic.DeviceSpec> sinks,
                                    boolean explicitChange) {
        if (res == null) return;
        boolean reopenPending = snap != null && snap.reopenPending;
        boolean activeConfirmed = res.hasActiveStreams && !reopenPending;
        int actualId = snap != null ? snap.actualDeviceId : 0;
        if (res.hasActiveStreams && reopenPending && !explicitChange) return;

        String key = (pref != null ? pref.mode + "|" + pref.deviceKey : "auto|")
            + "|" + res.status
            + "|" + res.targetDeviceId
            + "|" + (activeConfirmed ? actualId : 0)
            + "|" + res.routeOverridden;

        synchronized (stateLock) {
            if (key.equals(lastLoggedRouteKey)) return;
            if (!explicitChange && lastLoggedRouteKey.isEmpty()
                    && res.status == AudioOutputLogic.STATUS_AUTO && !activeConfirmed) {
                lastLoggedRouteKey = key;
                return;
            }
            lastLoggedRouteKey = key;
        }

        String msg;
        if (res.routeOverridden) {
            String reqName = res.matchedDevice != null
                ? devicePrimaryLabel(res.matchedDevice) : savedPreferenceDisplayLabel(pref);
            String actName = actualRouteLabel(res, snap, sinks);
            if (actName.isEmpty()) actName = "id=" + actualId;
            msg = "Audio route overridden by Android: requested \"" + reqName
                + "\" (id=" + res.targetDeviceId + "), actual \"" + actName
                + "\" (id=" + actualId + ")";
        } else if (res.status == AudioOutputLogic.STATUS_FALLBACK_UNPLUGGED) {
            msg = "Audio output \"" + savedPreferenceDisplayLabel(pref)
                + "\" disconnected; temporarily using system default";
        } else if (res.status == AudioOutputLogic.STATUS_MATCHED && res.matchedDevice != null) {
            String name = devicePrimaryLabel(res.matchedDevice);
            if (activeConfirmed) {
                msg = "Audio output active: \"" + name + "\" (id=" + res.targetDeviceId + ")";
            } else {
                msg = "Audio output set to \"" + name + "\" (id=" + res.targetDeviceId + ")";
            }
        } else {
            if (activeConfirmed && actualId > 0) {
                String actName = actualRouteLabel(res, snap, sinks);
                msg = "Audio output active (Auto): \""
                    + (actName.isEmpty() ? ("id=" + actualId) : actName)
                    + "\" (id=" + actualId + ")";
            } else {
                msg = "Audio output set to Auto (follow system)";
            }
        }
        AppLogStore.append("", AppLogStore.CAT_EVENT, "audio", msg);
    }

    /* ---- State Getters ---- */

    public List<AudioOutputLogic.DeviceSpec> getAvailableDevices() { return availableDevices; }
    public AudioOutputLogic.SavedPreference getSavedPreference() { return savedPref; }
    public AudioOutputLogic.ResolutionResult getResolution() { return resolution; }
    AudioOutputLogic.RouteSnapshot getRouteSnapshot() { return routeSnapshot; }

    /* ---- Localized Label Helpers ---- */

    static String categoryLabel(int cat) {
        switch (cat) {
            case AudioOutputLogic.CAT_AUTO:      return I18n.t(S.audio_auto_title);
            case AudioOutputLogic.CAT_SPEAKER:   return I18n.t(S.audio_cat_speaker);
            case AudioOutputLogic.CAT_HDMI:      return I18n.t(S.audio_cat_hdmi);
            case AudioOutputLogic.CAT_BLUETOOTH: return I18n.t(S.audio_cat_bluetooth);
            case AudioOutputLogic.CAT_USB:       return I18n.t(S.audio_cat_usb);
            case AudioOutputLogic.CAT_WIRED:     return I18n.t(S.audio_cat_wired);
            case AudioOutputLogic.CAT_OTHER:
            default:                             return I18n.t(S.audio_cat_other);
        }
    }

    static String categoryShortLabel(int cat) {
        switch (cat) {
            case AudioOutputLogic.CAT_AUTO:      return I18n.t(S.audio_auto_short);
            case AudioOutputLogic.CAT_SPEAKER:   return I18n.t(S.audio_cat_speaker_short);
            case AudioOutputLogic.CAT_HDMI:      return I18n.t(S.audio_cat_hdmi_short);
            case AudioOutputLogic.CAT_BLUETOOTH: return I18n.t(S.audio_cat_bluetooth_short);
            case AudioOutputLogic.CAT_USB:       return I18n.t(S.audio_cat_usb_short);
            case AudioOutputLogic.CAT_WIRED:     return I18n.t(S.audio_cat_wired_short);
            case AudioOutputLogic.CAT_OTHER:
            default:                             return I18n.t(S.audio_cat_other_short);
        }
    }

    public static String devicePrimaryLabel(AudioOutputLogic.DeviceSpec d) {
        if (d == null) return "";
        return AudioOutputLogic.formatPrimaryLabel(d, categoryLabel(d.category), Build.MODEL);
    }

    static String deviceShortLabel(AudioOutputLogic.DeviceSpec d, int maxChars) {
        if (d == null) return "";
        return AudioOutputLogic.formatShortLabel(d, categoryShortLabel(d.category), Build.MODEL, maxChars);
    }

    public static String deviceSubtitle(AudioOutputLogic.DeviceSpec d) {
        if (d == null) return "";
        String pri = devicePrimaryLabel(d);
        String cat = categoryLabel(d.category);
        return AudioOutputLogic.shouldShowCategorySubtitle(d, pri, cat) ? cat : "";
    }

    public static String savedPreferenceDisplayLabel(AudioOutputLogic.SavedPreference pref) {
        if (pref == null || pref.isAuto()) return I18n.t(S.audio_auto_title);
        if (!pref.deviceLabel.isEmpty()) return pref.deviceLabel;
        return categoryLabel(AudioOutputLogic.categoryForType(pref.deviceType));
    }

    private static String shortenLabel(String raw, int maxChars) {
        String s = raw != null ? raw.trim() : "";
        if (maxChars >= 4 && s.length() > maxChars) {
            int cut = maxChars - 1;
            if (cut > 0 && Character.isHighSurrogate(s.charAt(cut - 1))) cut--;
            while (cut > 0 && Character.isWhitespace(s.charAt(cut - 1))) cut--;
            return s.substring(0, cut) + "\u2026";
        }
        return s;
    }

    public String currentSummaryLabel(Context ctx) {
        if (ctx != null && !initialized) {
            refreshStateSilent(ctx, false);
        }
        AudioOutputLogic.SavedPreference pref = savedPref;
        AudioOutputLogic.ResolutionResult res = resolution;
        if (pref == null || pref.isAuto() || res == null || res.status == AudioOutputLogic.STATUS_AUTO) {
            return I18n.t(S.audio_auto_short);
        }
        if (res.status == AudioOutputLogic.STATUS_MATCHED && res.matchedDevice != null) {
            return deviceShortLabel(res.matchedDevice, 18);
        }
        String savedName = !pref.deviceLabel.isEmpty()
            ? pref.deviceLabel
            : categoryShortLabel(AudioOutputLogic.categoryForType(pref.deviceType));
        return I18n.t(S.audio_summary_offline, shortenLabel(savedName, 14));
    }

    private static String actualRouteLabel(AudioOutputLogic.ResolutionResult res,
                                           AudioOutputLogic.RouteSnapshot snap,
                                           List<AudioOutputLogic.DeviceSpec> sinks) {
        if (res != null && res.actualDevice != null) {
            return devicePrimaryLabel(res.actualDevice);
        }
        if (snap != null && snap.actualDeviceId > 0) {
            AudioOutputLogic.DeviceSpec raw = AudioOutputLogic.findById(sinks, snap.actualDeviceId);
            if (raw != null) {
                return devicePrimaryLabel(raw);
            }
        }
        return "";
    }

    public String currentActualRouteLabel() {
        return actualRouteLabel(resolution, routeSnapshot, allSinkDevices);
    }
}
