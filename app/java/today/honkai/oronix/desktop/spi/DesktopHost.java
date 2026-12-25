package today.honkai.oronix.desktop.spi;

import java.nio.ByteBuffer;

/**
 * Host capability facade provided by Oronix to a {@link DesktopSession}, guarded by
 * {@code sessionGen} fencing and resource quotas.
 *
 * <p>All methods must be called on the main thread except {@link #log(int, String, String)},
 * which is thread-safe. Input coordinates routed to Wayland are in target window (or popup)
 * local physical pixels.</p>
 */
public interface DesktopHost {
    /* configureWindow stateFlags bitmask (xdg_toplevel.state + host culling/CSD crop) */
    int WIN_STATE_ACTIVATED    = 1 << 0;
    int WIN_STATE_MAXIMIZED    = 1 << 1;
    int WIN_STATE_FULLSCREEN   = 1 << 2;
    int WIN_STATE_RESIZING     = 1 << 3;
    int WIN_STATE_TILED_LEFT   = 1 << 4;
    int WIN_STATE_TILED_RIGHT  = 1 << 5;
    int WIN_STATE_TILED_TOP    = 1 << 6;
    int WIN_STATE_TILED_BOTTOM = 1 << 7;
    int WIN_STATE_CULLED       = 1 << 8;
    int WIN_STATE_CSD_CROP     = 1 << 9;

    /* Overlay texture pixel formats */
    int PIXEL_FORMAT_RGBA_8888_PREMUL = 1;
    int PIXEL_FORMAT_ARGB_8888_PREMUL = 2;

    /* Hardware cursor shapes for zero-wakeup updateCursor(...) */
    int CURSOR_CLIENT      = 0;
    int CURSOR_ARROW       = 1;
    int CURSOR_RESIZE_EW   = 2;
    int CURSOR_RESIZE_NS   = 3;
    int CURSOR_RESIZE_NWSE = 4;
    int CURSOR_RESIZE_NESW = 5;
    int CURSOR_GRAB        = 6;

    /* Haptic feedback presets */
    int HAPTIC_CLICK      = 1;
    int HAPTIC_SNAP       = 2;
    int HAPTIC_LONG_PRESS = 3;

    /* Log levels */
    int LOG_DEBUG = 0;
    int LOG_INFO  = 1;
    int LOG_WARN  = 2;
    int LOG_ERROR = 3;

    /* Controlled desktop exit / fallback reasons */
    int EXIT_USER_REQUEST        = 1;
    int EXIT_FALLBACK_ROOTLESS   = 2;
    int EXIT_UNSUPPORTED_DISPLAY = 3;

    /* --- 1. Wayland window configuration and focus --- */
    void configureWindow(int winId, int logicalW, int logicalH, int scale120, int stateFlags);
    void setWindowFocus(int winId, boolean focused);
    void requestCloseWindow(int winId);
    boolean dismissPopups(int winId);
    default void setWindowRefreshRate(int winId, float refreshHz) {}

    /* --- 2. In-process input routing and zero-wakeup hardware cursor --- */
    void routePointer(int winId, int popupId, int kind, int timeMs, float localX, float localY, int arg);
    void routePointerRelative(int winId, float dx, float dy, long timeUs);
    void routePointerGesture(int winId, int popupId, int kind, int phase, int timeMs, int fingers,
                             float localX, float localY, float dx, float dy, float scale, float rotation);
    void unlockPointer(int winId);
    void routeTouch(int winId, int popupId, int kind, int timeMs, int pointerId, float localX, float localY);
    void routeStylus(int winId, int popupId, int kind, int toolKind, int timeMs,
                     float localX, float localY, float pressure, float distance,
                     float tiltXDeg, float tiltYDeg, int buttons);
    void routeKey(int winId, int timeMs, int evdevKey, int state, int modsDepressed, int modsLocked);
    void setVirtualModifiers(int winId, int virtMask);
    default void updateCursor(int targetWinId, float canvasXPx, float canvasYPx, int cursorShape, boolean visible) {}

    /* --- 3. In-process IME routing --- */
    void setImeTargetWindow(int winId);
    void requestShowIme(int winId);
    void requestHideIme();

    /* --- 4. Overlay RGBA texture pool (host-allocated texId 1..64, 32 MiB total VRAM quota) --- */
    /**
     * Allocates ({@code texId == 0}) or replaces ({@code texId > 0}) an RGBA8888 premultiplied
     * overlay texture. Reads {@code height} rows of {@code width * 4} bytes stepping by
     * {@code strideBytes} starting at {@code rgbaPremul.position()}.
     *
     * @return host-assigned {@code texId} in {@code [1..MAX_OVERLAY_TEXTURES]}, or {@code 0} on error/quota exceeded
     */
    int uploadOverlayTexture(int texId, int width, int height, ByteBuffer rgbaPremul, int strideBytes);

    /**
     * Uploads a dirty sub-rectangle into an existing overlay texture. Reads {@code dirtyH} rows of
     * {@code dirtyW * 4} bytes stepping by {@code strideBytes} starting at {@code rgbaPremul.position()},
     * enabling zero-copy sub-rect updates directly from a full-texture DirectByteBuffer.
     */
    boolean updateOverlayTextureRect(int texId, int dirtyX, int dirtyY, int dirtyW, int dirtyH,
                                     ByteBuffer rgbaPremul, int strideBytes);

    default int uploadOverlayTextureInts(int texId, int width, int height,
                                         int[] pixels, int offset, int stridePx, int pixelFormat) { return 0; }

    void releaseOverlayTexture(int texId);

    /* --- 5. Launcher, window icons, and frame scheduling --- */
    void openAppLauncher();
    default DesktopAppEntry[] listLaunchableApps() { return new DesktopAppEntry[0]; }
    default boolean launchApp(String instanceId, String appKey) { return false; }
    default boolean readWindowIconRgba(int winId, ByteBuffer dstRgba, int maxW, int maxH, int[] outWH) { return false; }
    void requestFrame();
    default void setPreferredRefreshRate(float hz) {}
    default void performHapticFeedback(int hapticType) {}

    /* --- 6. Isolated plugin preferences (oronix_desktop_prefs, physically separate from oronix_prefs/oronix_secrets) --- */
    default String getPluginPref(String key, String defaultValue) { return defaultValue; }
    default void putPluginPref(String key, String value) {}
    default void removePluginPref(String key) {}

    /* --- 7. Rate-limited logging and controlled exit --- */
    void log(int level, String tag, String message);
    void requestExitDesktop(int reason, String detail);
}
