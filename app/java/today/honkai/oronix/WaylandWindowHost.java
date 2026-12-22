package today.honkai.oronix;

/**
 * Abstraction for the active display host of a Wayland window (either a local
 * WaylandActivity on Display 0 or ExternalDisplayController projecting via Presentation).
 */
interface WaylandWindowHost {
    boolean isHostAlive();
    boolean isExternalHost();

    void onHostTitleChanged(int winId, String title);
    void onHostClientSizeChanged(int winId, int w, int h);
    void onHostRequestVsync(int winId);

    void onHostPopupOpen(int winId, int popupId, int x, int y, int w, int h);
    void onHostPopupUpdate(int winId, int popupId, int x, int y, int w, int h);
    void onHostPopupRaise(int winId, int popupId);
    void onHostPopupClose(int winId, int popupId);

    void onHostImeState(int winId, int state, int hint, int purpose, boolean suppressAuto);
    void onHostImeSurrounding(int winId, byte[] utf8, int cursorByte, int anchorByte, int cause);
    void onHostImeCursor(int winId, int x, int y, int w, int h);

    void onHostPointerLockChanged(int winId, boolean locked);
}
