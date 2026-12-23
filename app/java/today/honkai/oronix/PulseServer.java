package today.honkai.oronix;

import java.io.File;
import today.honkai.oronix.core.AppLogStore;

/** Reference-counted loopback PulseAudio native TCP bridge shared across running Linux instances. */
public final class PulseServer {
    public static final String COOKIE_NAME = "pulse-cookie";

    private static final class Native {
        static { System.loadLibrary("pabridge"); }
        static void ensureLoaded() {}
    }

    private static int refCount = 0;
    private static volatile int listenPort = 0;

    public static synchronized int acquire(File runtimeDir) {
        if (listenPort > 0) {
            refCount++;
            return listenPort;
        }
        if (runtimeDir == null) return 0;
        Native.ensureLoaded();
        String cookiePath = new File(runtimeDir, COOKIE_NAME).getAbsolutePath();
        int port = nativeStart(cookiePath);
        if (port > 0) {
            listenPort = port;
            refCount = 1;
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
            AppLogStore.append("", AppLogStore.CAT_EVENT, "audio", "PulseAudio bridge stopped");
        }
    }

    static int port() { return listenPort; }
    public static boolean isRunning() { return listenPort > 0; }

    private static native int nativeStart(String cookiePath);
    private static native void nativeStop();
}
