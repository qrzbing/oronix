package today.honkai.oronix.display;

/**
 * Abstraction for the active display host of a Wayland window (either a local
 * WaylandActivity on Display 0 or ExternalDisplayController projecting via Presentation).
 */
interface WaylandWindowHost {
    boolean isHostAlive();

    void onHostTitleChanged(int winId, String title);
    void onHostClientSizeChanged(int winId, int w, int h);
    void onHostRequestVsync(int winId);

    void onHostPopupOpen(int winId, int popupId, int x, int y, int w, int h);
    void onHostPopupClose(int winId, int popupId);

    void onHostImeState(int winId, int state, int hint, int purpose, boolean suppressAuto);
    void onHostImeSurrounding(int winId, byte[] utf8, int cursorByte, int anchorByte, int cause);
    void onHostImeCursor(int winId, int x, int y, int w, int h);

    void onHostPointerLockChanged(int winId, boolean locked);

    default void onHostWmRequest(int winId, int action, int arg0, int arg1) {}

    default void onHostReattachSurface(int winId) {}
}
