package today.honkai.oronix.x11;

import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.util.Log;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * Host-side X11 XDND v5 source bridge over Xwayland's Unix domain socket.
 * Enables dropping Android files/images/text onto unfocused X11 apps (WPS, Qt5, GTK, Electron)
 * in split-screen mode without requiring X11 input focus.
 *
 * shortcut: omits hover-time XdndPosition live preview (atomic drop-time handshake only);
 * add a persistent hover session if X11 apps need live drag-over target highlighting.
 */
final class X11DndBridge {
    private static final String TAG = "Oronix";
    private static final int MAX_SUN_PATH = 104;
    private static final Object X11_DND_LOCK = new Object();

    static boolean performDrop(List<String> sockPaths, String winTitle, String winAppId,
                               float x, float y, int viewW, int viewH,
                               List<DndLogic.PayloadEntry> entries) {
        if (sockPaths == null || sockPaths.isEmpty() || entries == null || entries.isEmpty()) {
            return false;
        }
        synchronized (X11_DND_LOCK) {
            for (String path : sockPaths) {
                if (path == null || path.isEmpty() || path.getBytes(StandardCharsets.UTF_8).length >= MAX_SUN_PATH) {
                    continue;
                }
                try (LocalSocket s = new LocalSocket()) {
                    s.connect(new LocalSocketAddress(path, LocalSocketAddress.Namespace.FILESYSTEM));
                    XdndClientSession session = new XdndClientSession(
                        s.getInputStream(), s.getOutputStream(), s::setSoTimeout);
                    if (session.performDrop(winTitle, winAppId, x, y, viewW, viewH, entries)) {
                        return true;
                    }
                } catch (IOException e) {
                    Log.d(TAG, "X11 DnD unavailable on " + path + ": " + e.getMessage());
                }
            }
            return false;
        }
    }
}
