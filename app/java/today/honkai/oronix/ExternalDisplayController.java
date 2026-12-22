package today.honkai.oronix;

import android.app.Activity;
import android.content.Context;
import java.util.Collections;
import java.util.List;

/**
 * Coordinates external Presentation displays, single-window projection, DisplayManager
 * monitoring, and TouchpadControllerActivity host lifecycle.
 * Frozen compile-contract stub; implemented in full by S2-2.
 */
final class ExternalDisplayController implements WaylandWindowHost {
    static final String TOUCHPAD_ACTIVITY_CLASS = "today.honkai.oronix.TouchpadControllerActivity";
    static final String EXTRA_DISPLAY_ID = "ext_display_id";
    static final String EXTRA_INITIAL_WIN_ID = "ext_initial_win_id";

    interface ExternalDisplayListener {
        void onExternalStateChanged();
        default void onExternalDisplayConnected(ExternalDisplayLogic.DisplaySpec display) {}
    }

    interface TouchpadHostCallback {
        void onProjectedWindowChanged(int winId, String title,
                                      int cachedImeState, int cachedImeHint,
                                      int cachedImePurpose, boolean cachedImeSuppressAuto,
                                      boolean cachedPointerLocked);
        void onProjectedWindowTitleChanged(int winId, String title);
        void onExternalMetricsChanged(ExternalDisplayLogic.DisplaySpec display,
                                      ExternalDisplayLogic.ExternalViewport viewport,
                                      float refreshHz);
        void onProjectedImeState(int winId, int state, int hint, int purpose, boolean suppressAuto);
        void onProjectedImeSurrounding(int winId, byte[] utf8, int cursorByte, int anchorByte, int cause);
        void onProjectedImeCursor(int winId, int x, int y, int w, int h);
        void onProjectedPointerLockChanged(int winId, boolean locked);
        void onProjectionEnded(boolean disconnected);
        default String[] getIdleBannerLabels() { return null; }
    }

    private static final ExternalDisplayController INSTANCE = new ExternalDisplayController();

    private ExternalDisplayController() {}

    static ExternalDisplayController getInstance() { return INSTANCE; }
    static boolean isProjecting() { return false; }
    static boolean isExternalModeActive() { return isProjecting(); }
    static boolean isExternalDisplayConnected() { return INSTANCE.hasAvailableDisplay(); }
    static boolean isControllerActivity(Activity act) { return false; }

    void ensureMonitoring(Context ctx) {}
    void addListener(ExternalDisplayListener l) {}
    void removeListener(ExternalDisplayListener l) {}

    List<ExternalDisplayLogic.DisplaySpec> getAvailableDisplays() { return Collections.emptyList(); }
    boolean hasAvailableDisplay() { return false; }
    ExternalDisplayLogic.DisplaySpec getPrimaryAvailableDisplay() { return null; }
    ExternalDisplayLogic.DisplaySpec getActiveDisplay() { return null; }
    ExternalDisplayLogic.ExternalViewport getActiveViewport() { return null; }
    float getActiveRefreshHz() { return 60f; }
    int getProjectedWinId() { return 0; }
    boolean hasProjectedPopups() { return false; }
    String connectedDisplayLabel() { return ""; }
    int externalDispWidth() { return 0; }
    int externalDispHeight() { return 0; }
    float externalDispPxPerLogicalPx() { return 1f; }

    boolean startProjection(Activity caller, int displayId, int initialWinId) { return false; }
    void stopProjection(boolean handbackToPhone) {}
    boolean switchToWindow(int winId) { return false; }
    boolean cycleWindow(boolean reverse) { return false; }
    void onDisplaySettingsChanged() {}

    boolean attachController(Activity controllerAct, TouchpadHostCallback callback) { return false; }
    void onControllerResumed(Activity controllerAct) {}
    void onControllerDestroyed(Activity controllerAct, boolean finishing) {}
    void notifyCursorMoved() {}

    @Override public boolean isHostAlive() { return false; }
    @Override public boolean isExternalHost() { return true; }
    @Override public void onHostTitleChanged(int winId, String title) {}
    @Override public void onHostClientSizeChanged(int winId, int w, int h) {}
    @Override public void onHostRequestVsync(int winId) {}
    @Override public void onHostPopupOpen(int winId, int popupId, int x, int y, int w, int h) {}
    @Override public void onHostPopupUpdate(int winId, int popupId, int x, int y, int w, int h) {}
    @Override public void onHostPopupRaise(int winId, int popupId) {}
    @Override public void onHostPopupClose(int winId, int popupId) {}
    @Override public void onHostImeState(int winId, int state, int hint, int purpose, boolean suppressAuto) {}
    @Override public void onHostImeSurrounding(int winId, byte[] utf8, int cursorByte, int anchorByte, int cause) {}
    @Override public void onHostImeCursor(int winId, int x, int y, int w, int h) {}
    @Override public void onHostPointerLockChanged(int winId, boolean locked) {}
}
