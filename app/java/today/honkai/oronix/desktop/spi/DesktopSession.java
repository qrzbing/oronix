package today.honkai.oronix.desktop.spi;

/**
 * Desktop window-manager session contract implemented by the plugin APK and invoked
 * serially by the Oronix host on the main UI / Choreographer thread.
 *
 * <p>All canvas coordinates are in physical pixels (top-left origin {@code (0, 0)}) unless
 * explicitly suffixed with {@code Log} for Wayland protocol logical pixels.</p>
 */
public interface DesktopSession {
    /* Touch actions (aligned with MotionEvent.getActionMasked()) */
    int TOUCH_DOWN         = 0;
    int TOUCH_UP           = 1;
    int TOUCH_MOVE         = 2;
    int TOUCH_CANCEL       = 3;
    int TOUCH_POINTER_DOWN = 5;
    int TOUCH_POINTER_UP   = 6;

    /* Pointer kinds (aligned with WaylandServer.nativePointer) */
    int PTR_MOTION        = 0;
    int PTR_BUTTON_DOWN   = 1;
    int PTR_BUTTON_UP     = 2;
    int PTR_SCROLL        = 3;
    int PTR_LEAVE         = 4;
    int PTR_RELATIVE_MOVE = 5;

    /* Stylus kinds (aligned with WaylandServer.nativeTablet) */
    int STYLUS_HOVER    = 0;
    int STYLUS_DOWN     = 1;
    int STYLUS_MOVE     = 2;
    int STYLUS_UP       = 3;
    int STYLUS_PROX_OUT = 4;
    int STYLUS_CANCEL   = 5;

    /* Keyboard actions */
    int KEY_DOWN = 0;
    int KEY_UP   = 1;

    /* Android drag-and-drop actions */
    int DND_ENTER    = 1;
    int DND_LOCATION = 2;
    int DND_EXIT     = 3;
    int DND_DROP     = 4;

    /* xdg-decoration modes */
    int DECO_MODE_UNSET  = 0;
    int DECO_MODE_CLIENT = 1;
    int DECO_MODE_SERVER = 2;

    /* xdg_toplevel client requests */
    int TOPLEVEL_REQ_MOVE             = 1;
    int TOPLEVEL_REQ_RESIZE           = 2;
    int TOPLEVEL_REQ_SHOW_MENU        = 3;
    int TOPLEVEL_REQ_SET_MAXIMIZED    = 4;
    int TOPLEVEL_REQ_UNSET_MAXIMIZED  = 5;
    int TOPLEVEL_REQ_SET_FULLSCREEN   = 6;
    int TOPLEVEL_REQ_UNSET_FULLSCREEN = 7;
    int TOPLEVEL_REQ_SET_MINIMIZED    = 8;

    /* --- 1. Display and system environment --- */
    void onDisplayChanged(DesktopHostInfo info);
    void onInsetsChanged(int safeLeftPx, int safeTopPx, int safeRightPx, int safeBottomPx,
                         int imeBottomPx, boolean imeVisible);
    default void onThemeChanged(boolean darkTheme, String localeTag) {}
    default void onTrimMemory(int level) {}

    /* --- 2. Wayland window, decoration, request, popup, IME, and pointer-lock lifecycle --- */
    void onWindowOpened(DesktopWindowMeta meta);
    void onWindowMetaChanged(DesktopWindowMeta meta);
    void onWindowClientSizeChanged(int winId, int clientW, int clientH);
    void onWindowClosed(int winId);
    default void onWindowActivateRequested(int winId) {}
    default void onWindowDecorationChanged(int winId, boolean bound, int clientReqMode, int activeMode) {}
    default void onWindowToplevelRequest(int winId, int reqKind, int arg0, int arg1) {}
    default void onWindowLimitsChanged(int winId, int minWLog, int minHLog, int maxWLog, int maxHLog) {}
    default void onPopupOpened(int winId, int popupId, int relXPx, int relYPx, int wPx, int hPx) {}
    default void onPopupClosed(int winId, int popupId) {}
    default void onImeStateChanged(int winId, boolean active, int hint, int purpose) {}
    default void onImeCursorChanged(int winId, int xPx, int yPx, int wPx, int hPx) {}
    default void onPointerLockChanged(int winId, boolean locked) {}
    default void onAppCatalogChanged() {}

    /* --- 3. 120Hz zero-GC physics and frame emission --- */
    /**
     * Invoked on Choreographer VSync ticks.
     *
     * @param nowNs monotonic {@code CLOCK_MONOTONIC} timestamp in nanoseconds
     * @param out   host-preallocated and reset frame output buffer
     */
    void onFrame(long nowNs, DesktopFrameOut out);

    /* --- 4. Zero-GC input routing (return true = consumed by WM, false = forward to Wayland) --- */
    /**
     * Multi-touch input. {@code pointerIds}, {@code xs}, {@code ys} are host-reused arrays valid
     * only for indices {@code [0..pointerCount - 1]}; implementations must not retain references.
     */
    boolean onTouchEvent(int action, int actionIndex, int pointerCount,
                         int[] pointerIds, float[] xs, float[] ys, long eventTimeMs);

    boolean onPointerEvent(int kind, long eventTimeMs, float x, float y,
                           float dx, float dy, int buttonOrFlags, int buttonState, int metaState);

    default boolean onPointerGesture(int kind, int phase, long eventTimeMs, int fingers,
                                     float x, float y, float dx, float dy,
                                     float scale, float rotation) { return false; }

    default boolean onStylusEvent(int kind, int toolKind, long eventTimeMs,
                                  float x, float y, float pressure, float distance,
                                  float tiltXDeg, float tiltYDeg, int buttons) { return false; }

    /**
     * Physical keyboard / KeyBridge event already processed through host {@code ModWatermark} and
     * {@code KeybindingLogic} physical key remapping.
     *
     * @param effMods normalized {@link DesktopSpiVersion#MOD_SHIFT}..{@link DesktopSpiVersion#MOD_SUPER}
     *                bitmask (including remapped physical modifiers and virtual modifier rail)
     */
    boolean onKeyEvent(int action, int evdevKey, int effMods, int lockedMods,
                       int repeatCount, long eventTimeMs, boolean fromKeyBridge,
                       boolean syntheticRelease);

    /** System back button / predictive back gesture. Returns true if handled by the WM. */
    default boolean onBackRequested() { return false; }

    /**
     * Host Android DnD hit test: given canvas coordinates {@code (canvasX, canvasY)}, returns
     * target {@code winId} and writes window-local physical coordinates into {@code outLocalXY[0..1]},
     * or returns {@code 0} if no window is hit.
     */
    default int onDragHitTest(int dndAction, float canvasX, float canvasY, float[] outLocalXY) { return 0; }

    /* --- 5. Session lifecycle --- */
    default void onResume() {}
    default void onPause() {}
    void onDestroy();
}
