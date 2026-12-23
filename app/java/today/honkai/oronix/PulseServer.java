package today.honkai.oronix;

import android.content.Context;
import java.io.File;
import today.honkai.oronix.core.AppLogStore;
import today.honkai.oronix.display.AudioOutputController;
import today.honkai.oronix.display.AudioOutputLogic;

/** Reference-counted loopback PulseAudio native TCP bridge shared across running Linux instances. */
public final class PulseServer {
    public static final String COOKIE_NAME = "pulse-cookie";

    static {
        System.loadLibrary("pabridge");
    }

    private static int refCount = 0;
    private static volatile int listenPort = 0;

    public static synchronized int acquire(Context ctx, File runtimeDir) {
        if (listenPort > 0) {
            refCount++;
            return listenPort;
        }
        if (runtimeDir == null) return 0;
        AudioOutputController.getInstance().syncAndResolveDeviceId(ctx);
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

    public static synchronized void release() {
        if (refCount > 0) refCount--;
        if (refCount == 0 && listenPort > 0) {
            listenPort = 0;
            PtyBridge.setPulsePort(0);
            nativeStop();
            AppLogStore.append("", AppLogStore.CAT_EVENT, "audio", "PulseAudio bridge stopped");
            AudioOutputController.getInstance().onPulseServerStateChanged(null, false);
        }
    }

    static int port() { return listenPort; }
    public static boolean isRunning() { return listenPort > 0; }

    public static void setOutputDeviceId(int deviceId) {
        nativeSetOutputDeviceId(deviceId);
    }

    public static AudioOutputLogic.RouteSnapshot getRouteSnapshot() {
        if (listenPort <= 0) return AudioOutputLogic.RouteSnapshot.EMPTY;
        return AudioOutputLogic.RouteSnapshot.unpack(nativeGetRouteSnapshot());
    }

    private static native int nativeStart(String cookiePath);
    private static native void nativeStop();
    private static native void nativeSetOutputDeviceId(int deviceId);
    private static native long nativeGetRouteSnapshot();
}
