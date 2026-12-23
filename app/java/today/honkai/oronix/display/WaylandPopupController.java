package today.honkai.oronix.display;

import android.os.SystemClock;
import android.util.SparseBooleanArray;

/**
 * Tracks active xdg_popup IDs rendered via native ASurfaceControl child layers
 * and notifies WaylandInputController when popups close.
 */
final class WaylandPopupController {
    private final WaylandActivity act;
    private final SparseBooleanArray scPopups = new SparseBooleanArray();

    WaylandPopupController(WaylandActivity act) {
        this.act = act;
    }

    boolean hasPopups() {
        return scPopups.size() > 0;
    }

    void onDestroy() {
        scPopups.clear();
    }

    void openPopup(int popupId, int x, int y, int w, int h) {
        closePopup(popupId);
        if (act.sv == null || act.isFinishing() || act.isDestroyed()) return;
        scPopups.put(popupId, true);
    }

    void closePopup(int popupId) {
        scPopups.delete(popupId);
        int now = (int) SystemClock.uptimeMillis();
        act.input.onPopupClosed(popupId, now);
    }
}
