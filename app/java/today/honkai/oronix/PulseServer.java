package today.honkai.oronix;

import java.io.File;

/** Reference-counted loopback PulseAudio native TCP bridge shared across running Linux instances. */
final class PulseServer {
    static final String COOKIE_NAME = "pulse-cookie";

    static {
        System.loadLibrary("pabridge");
    }

    private static int refCount = 0;
    private static int listenPort = 0;

    static synchronized int acquire(File runtimeDir) {
        if (listenPort > 0) {
            refCount++;
            return listenPort;
        }
        if (runtimeDir == null) return 0;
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

    static synchronized void release() {
        if (refCount > 0) refCount--;
        if (refCount == 0 && listenPort > 0) {
            PtyBridge.setPulsePort(0);
            nativeStop();
            listenPort = 0;
            AppLogStore.append("", AppLogStore.CAT_EVENT, "audio", "PulseAudio bridge stopped");
        }
    }

    static synchronized int port() { return listenPort; }

    private static native int nativeStart(String cookiePath);
    private static native void nativeStop();
}
