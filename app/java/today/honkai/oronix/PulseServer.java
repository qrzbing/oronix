package today.honkai.oronix;

import java.io.File;
import java.util.concurrent.CopyOnWriteArrayList;
import today.honkai.oronix.core.AppLogStore;

/** Reference-counted loopback PulseAudio native TCP bridge shared across running Linux instances. */
public final class PulseServer {
    public static final String COOKIE_NAME = "pulse-cookie";

    private static final class Native {
        static { System.loadLibrary("pabridge"); }
        static void ensureLoaded() {}
    }

    public interface ActiveStreamsListener {
        void onActiveStreamsChanged(boolean active);
    }

    /** Leaf lock guarding cached mic config & live JNI updates without contending with nativeStop(). */
    private static final Object MIC_CFG_LOCK = new Object();

    private static int refCount = 0;
    private static volatile int listenPort = 0;
    private static volatile boolean activeStreams = false;
    private static volatile boolean activeRecordStreams = false;
    private static volatile ActiveStreamsListener activeStreamsListener;
    private static final CopyOnWriteArrayList<ActiveStreamsListener> activeRecordListeners =
        new CopyOnWriteArrayList<>();
    private static boolean micEnabled = false;
    private static int micPreset = 0;

    public static synchronized int acquire(File runtimeDir) {
        if (listenPort > 0) {
            refCount++;
            return listenPort;
        }
        if (runtimeDir == null) return 0;
        Native.ensureLoaded();
        String cookiePath = new File(runtimeDir, COOKIE_NAME).getAbsolutePath();
        boolean initMic;
        int initPreset;
        synchronized (MIC_CFG_LOCK) {
            initMic = micEnabled;
            initPreset = micPreset;
        }
        nativeSetMicPreset(initPreset);
        nativeSetMicEnabled(initMic);
        int port = nativeStart(cookiePath);
        if (port > 0) {
            listenPort = port;
            refCount = 1;
            /* Re-sync under MIC_CFG_LOCK in case setMicConfig() raced with nativeStart(). */
            synchronized (MIC_CFG_LOCK) {
                nativeSetMicPreset(micPreset);
                nativeSetMicEnabled(micEnabled);
            }
            PtyBridge.setPulsePort(port);
            AppLogStore.append("", AppLogStore.CAT_EVENT, "audio",
                "PulseAudio bridge started (tcp:127.0.0.1:" + port + ", AAudio)");
        } else {
            AppLogStore.append("", AppLogStore.CAT_EVENT, "audio", "PulseAudio bridge failed to start");
        }
        return port;
    }

    public static synchronized void release() {
        if (refCount > 0) refCount--;
        if (refCount == 0 && listenPort > 0) {
            listenPort = 0;
            PtyBridge.setPulsePort(0);
            nativeStop();
            activeStreams = false;
            boolean wasRec = activeRecordStreams;
            activeRecordStreams = false;
            if (wasRec) notifyActiveRecordListeners(false);
            AppLogStore.append("", AppLogStore.CAT_EVENT, "audio", "PulseAudio bridge stopped");
        }
    }

    public static void setActiveStreamsListener(ActiveStreamsListener listener) {
        activeStreamsListener = listener;
    }

    public static void addActiveRecordStreamsListener(ActiveStreamsListener listener) {
        if (listener != null) activeRecordListeners.addIfAbsent(listener);
    }

    public static void removeActiveRecordStreamsListener(ActiveStreamsListener listener) {
        if (listener != null) activeRecordListeners.remove(listener);
    }

    public static boolean hasActiveStreams() { return activeStreams; }

    public static void setHostGain(float gain) {
        if (listenPort > 0) nativeSetHostGain(gain);
    }

    public static void setMicConfig(boolean enabled, int preset) {
        boolean changed;
        synchronized (MIC_CFG_LOCK) {
            changed = (micEnabled != enabled);
            micEnabled = enabled;
            micPreset = preset;
            if (listenPort > 0) {
                nativeSetMicPreset(preset);
                nativeSetMicEnabled(enabled);
            }
        }
        if (changed) {
            AppLogStore.append("", AppLogStore.CAT_EVENT, "audio",
                enabled ? "Microphone source enabled (oronix-source)" : "Microphone source disabled");
        }
    }

    public static boolean hasActiveRecordStreams() {
        return listenPort > 0 && (activeRecordStreams || nativeHasActiveRecordStreams());
    }

    /* Invoked from native client_thread without holding PulseServer.class monitor. */
    static void onNativeActiveStreamsChanged(boolean active) {
        activeStreams = active;
        ActiveStreamsListener l = activeStreamsListener;
        if (l != null) {
            try { l.onActiveStreamsChanged(active); } catch (Throwable ignored) {}
        }
    }

    /* Invoked from native client_thread without holding PulseServer.class monitor. */
    static void onNativeActiveRecordStreamsChanged(boolean active) {
        boolean prev = activeRecordStreams;
        activeRecordStreams = active;
        if (prev != active) {
            AppLogStore.append("", AppLogStore.CAT_EVENT, "audio",
                active ? "Linux microphone capture started" : "Linux microphone capture stopped");
        }
        notifyActiveRecordListeners(active);
    }

    private static void notifyActiveRecordListeners(boolean active) {
        for (ActiveStreamsListener l : activeRecordListeners) {
            try { l.onActiveStreamsChanged(active); } catch (Throwable ignored) {}
        }
    }

    static int port() { return listenPort; }
    public static boolean isRunning() { return listenPort > 0; }

    private static native int nativeStart(String cookiePath);
    private static native void nativeStop();
    private static native void nativeSetHostGain(float gain);
    private static native void nativeSetMicEnabled(boolean enabled);
    private static native void nativeSetMicPreset(int preset);
    private static native boolean nativeHasActiveRecordStreams();
}
