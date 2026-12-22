package today.honkai.oronix;

import android.content.Context;
import java.io.File;

/** Reference-counted loopback PulseAudio native TCP bridge shared across running Linux instances. */
final class PulseServer {
    static final String COOKIE_NAME = "pulse-cookie";

    static {
        System.loadLibrary("pabridge");
    }

    private static int refCount = 0;
    private static int listenPort = 0;

    static synchronized int acquire(Context ctx, File runtimeDir) {
        if (listenPort > 0) {
            refCount++;
            return listenPort;
        }
        if (runtimeDir == null) return 0;
        int initDev = AudioOutputController.getInstance().syncAndResolveDeviceId(ctx);
        nativeSetOutputDeviceId(initDev);
        String cookiePath = new File(runtimeDir, COOKIE_NAME).getAbsolutePath();
        int port = nativeStart(cookiePath);
        if (port > 0) {
            listenPort = port;
            refCount = 1;
            PtyBridge.setPulsePort(port);
            AppLogStore.append("", AppLogStore.CAT_EVENT, "audio",
                "PulseAudio bridge started (tcp:127.0.0.1:" + port + ", AAudio)");
            AudioOutputController.getInstance().onPulseServerStateChanged(ctx, true);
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
            AudioOutputController.getInstance().onPulseServerStateChanged(null, false);
        }
    }

    static synchronized int port() { return listenPort; }
    static synchronized boolean isRunning() { return listenPort > 0; }

    static synchronized void setOutputDeviceId(int deviceId) {
        nativeSetOutputDeviceId(deviceId);
    }

    static AudioOutputLogic.RouteSnapshot getRouteSnapshot() {
        if (!isRunning()) return AudioOutputLogic.RouteSnapshot.EMPTY;
        return AudioOutputLogic.RouteSnapshot.unpack(nativeGetRouteSnapshot());
    }

    private static native int nativeStart(String cookiePath);
    private static native void nativeStop();
    private static native void nativeSetOutputDeviceId(int deviceId);
    private static native long nativeGetRouteSnapshot();
}
