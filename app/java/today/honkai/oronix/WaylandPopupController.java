package today.honkai.oronix;

import android.graphics.PixelFormat;
import android.os.SystemClock;
import android.util.SparseArray;
import android.util.SparseBooleanArray;
import android.view.Gravity;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.widget.PopupWindow;
import java.util.ArrayList;

/**
 * Manages xdg_popup PopupWindow instances, z-order raise queueing, repositioning on host
 * layout changes, and routing popup SurfaceView input directly into WaylandInputController.
 */
final class WaylandPopupController {
    private static final class PopupEntry {
        final PopupWindow pw;
        int x, y, w, h;
        boolean closed;

        PopupEntry(PopupWindow pw, int x, int y, int w, int h) {
            this.pw = pw;
            this.x = x;
            this.y = y;
            this.w = w;
            this.h = h;
        }
    }

    private final WaylandActivity act;
    private final SparseArray<PopupEntry> popups = new SparseArray<>();
    private final SparseBooleanArray scPopups = new SparseBooleanArray();
    private final ArrayList<Integer> pendingPopupRaises = new ArrayList<>();
    private int activePopupGesture = 0;
    private final Runnable flushPopupRaisesTask = this::flushPopupRaises;

    WaylandPopupController(WaylandActivity act) {
        this.act = act;
    }

    boolean hasPopups() {
        return popups.size() > 0 || scPopups.size() > 0;
    }

    void beginPopupGesture(int popupId) {
        activePopupGesture = popupId;
    }

    void endPopupGesture(int popupId) {
        if (activePopupGesture != popupId) return;
        activePopupGesture = 0;
        if (!pendingPopupRaises.isEmpty() && act.sv != null) {
            act.sv.removeCallbacks(flushPopupRaisesTask);
            /* Brief delay lets a quick tap on a dialog's close button close it without flickering. */
            act.sv.postDelayed(flushPopupRaisesTask, 50L);
        }
    }

    void clearPendingPopupRaises() {
        if (act.sv != null) act.sv.removeCallbacks(flushPopupRaisesTask);
        pendingPopupRaises.clear();
    }

    void onHostLayoutChanged(int l, int t, int r, int b, int ol, int ot, int or2, int ob) {
        if ((l != ol || t != ot || r != or2 || b != ob) && popups.size() > 0 && act.sv != null) {
            int[] loc = new int[2];
            act.sv.getLocationInWindow(loc);
            for (int i = 0; i < popups.size(); i++) {
                PopupEntry pe = popups.valueAt(i);
                if (pe != null && !pe.closed && pe.pw.isShowing()) {
                    try { pe.pw.update(loc[0] + pe.x, loc[1] + pe.y, pe.w, pe.h); } catch (Throwable ignored) {}
                }
            }
        }
    }

    void onPause() {
        clearPendingPopupRaises();
        activePopupGesture = 0;
    }

    void onDestroy() {
        clearPendingPopupRaises();
        activePopupGesture = 0;
        for (int i = 0; i < popups.size(); i++) {
            PopupEntry pe = popups.valueAt(i);
            pe.closed = true;
            try { if (pe.pw.isShowing()) pe.pw.dismiss(); } catch (Throwable ignored) {}
        }
        popups.clear();
        scPopups.clear();
    }

    void openPopup(int popupId, int x, int y, int w, int h) {
        closePopup(popupId);
        clearPendingPopupRaises();
        if (act.sv == null || act.isFinishing() || act.isDestroyed()) return;
        if (WaylandServer.hasSurfaceControl()) {
            scPopups.put(popupId, true);
            return;
        }
        SurfaceView psv = new SurfaceView(act);
        psv.setZOrderOnTop(true);
        psv.getHolder().setFormat(PixelFormat.TRANSLUCENT);
        psv.getHolder().addCallback(new SurfaceHolder.Callback() {
            @Override public void surfaceCreated(SurfaceHolder holder) {}
            @Override public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
                if (width > 0 && height > 0) {
                    WaylandServer.attachPopupSurface(popupId, holder.getSurface(), width, height);
                }
            }
            @Override public void surfaceDestroyed(SurfaceHolder holder) {
                act.input.onPopupClosed(popupId, (int) SystemClock.uptimeMillis());
                WaylandServer.detachPopupSurface(popupId);
            }
        });
        psv.setOnTouchListener((v, ev) -> act.input.handleTouchOrMouse(popupId, ev));
        psv.setOnGenericMotionListener((v, ev) -> act.input.handleGenericMotion(popupId, ev));
        PopupWindow pw = new PopupWindow(psv, Math.max(1, w), Math.max(1, h), false);
        pw.setBackgroundDrawable(null);
        pw.setTouchable(true);
        pw.setOutsideTouchable(false);
        pw.setClippingEnabled(true);
        PopupEntry pe = new PopupEntry(pw, x, y, Math.max(1, w), Math.max(1, h));
        popups.put(popupId, pe);
        Runnable show = () -> {
            if (pe.closed || act.isFinishing() || act.isDestroyed() || act.sv == null || act.sv.getWindowToken() == null) return;
            int[] loc = new int[2];
            act.sv.getLocationInWindow(loc);
            try {
                pw.showAtLocation(act.sv, Gravity.NO_GRAVITY, loc[0] + pe.x, loc[1] + pe.y);
            } catch (Throwable ignored) {}
        };
        if (act.sv.isAttachedToWindow() && act.sv.getWindowToken() != null) show.run();
        else act.sv.post(show);
    }

    void updatePopup(int popupId, int x, int y, int w, int h) {
        PopupEntry pe = popups.get(popupId);
        if (pe == null || pe.closed || act.sv == null) return;
        pe.x = x; pe.y = y; pe.w = Math.max(1, w); pe.h = Math.max(1, h);
        if (pe.pw.isShowing()) {
            int[] loc = new int[2];
            act.sv.getLocationInWindow(loc);
            try { pe.pw.update(loc[0] + pe.x, loc[1] + pe.y, pe.w, pe.h); } catch (Throwable ignored) {}
        }
    }

    void raisePopup(int popupId) {
        PopupEntry pe = popups.get(popupId);
        if (pe == null || pe.closed || popups.size() <= 1) return;
        if (activePopupGesture != 0) {
            pendingPopupRaises.remove((Integer) popupId);
            pendingPopupRaises.add(popupId);
            return;
        }
        reshowPopup(pe);
    }

    private void flushPopupRaises() {
        if (activePopupGesture != 0 || pendingPopupRaises.isEmpty()) return;
        ArrayList<Integer> ids = new ArrayList<>(pendingPopupRaises);
        pendingPopupRaises.clear();
        if (popups.size() <= 1) return;
        for (int id : ids) {
            PopupEntry pe = popups.get(id);
            if (pe != null && !pe.closed) reshowPopup(pe);
        }
    }

    private void reshowPopup(PopupEntry pe) {
        if (pe.closed || !pe.pw.isShowing() || act.isFinishing() || act.isDestroyed()
            || act.sv == null || act.sv.getWindowToken() == null) return;
        int[] loc = new int[2];
        act.sv.getLocationInWindow(loc);
        try {
            pe.pw.dismiss();
            pe.pw.setWidth(pe.w);
            pe.pw.setHeight(pe.h);
            pe.pw.showAtLocation(act.sv, Gravity.NO_GRAVITY, loc[0] + pe.x, loc[1] + pe.y);
        } catch (Throwable ignored) {}
    }

    void closePopup(int popupId) {
        scPopups.delete(popupId);
        int now = (int) SystemClock.uptimeMillis();
        act.input.onPopupClosed(popupId, now);
        if (activePopupGesture == popupId) activePopupGesture = 0;
        pendingPopupRaises.remove((Integer) popupId);
        PopupEntry pe = popups.get(popupId);
        if (pe == null) return;
        pe.closed = true;
        popups.remove(popupId);
        try { if (pe.pw.isShowing()) pe.pw.dismiss(); } catch (Throwable ignored) {}
    }
}
