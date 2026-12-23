package today.honkai.oronix.display;

import android.content.Context;
import android.hardware.display.DisplayManager;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Display;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import today.honkai.oronix.WaylandServer;

/**
 * Monitors Android DisplayManager presentation displays, builds sanitized DisplaySpec
 * snapshots, and notifies ExternalDisplayController of display add/change/remove events.
 */
final class ExternalDisplayMonitor {
    interface Listener {
        boolean shouldKeepListening();
        void onDisplayAdded(int displayId, ExternalDisplayLogic.DisplaySpec addedSpec);
        void onDisplayChanged(int displayId);
        void onDisplayRemoved(int displayId);
    }

    private final Listener listener;
    private Context appCtx;
    private DisplayManager displayManager;
    private boolean displayListenerRegistered = false;
    private volatile List<ExternalDisplayLogic.DisplaySpec> availableDisplays = Collections.emptyList();

    private final DisplayManager.DisplayListener displayListener = new DisplayManager.DisplayListener() {
        @Override
        public void onDisplayAdded(int displayId) {
            refreshAvailableDisplays();
            listener.onDisplayAdded(displayId, findAvailableDisplay(displayId));
        }

        @Override
        public void onDisplayChanged(int displayId) {
            refreshAvailableDisplays();
            listener.onDisplayChanged(displayId);
        }

        @Override
        public void onDisplayRemoved(int displayId) {
            refreshAvailableDisplays();
            listener.onDisplayRemoved(displayId);
        }
    };

    ExternalDisplayMonitor(Listener listener) {
        this.listener = listener;
    }

    Context ensureContext(Context ctx) {
        if (ctx != null) {
            appCtx = ctx.getApplicationContext();
        } else if (appCtx == null) {
            appCtx = WaylandServer.appContext();
        }
        if (displayManager == null && appCtx != null) {
            displayManager = (DisplayManager) appCtx.getSystemService(Context.DISPLAY_SERVICE);
        }
        return appCtx;
    }

    Context getAppContext() {
        return ensureContext(null);
    }

    void ensureMonitoring(Context ctx) {
        ensureContext(ctx);
        refreshAvailableDisplays();
        syncListener();
    }

    void syncListener() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            WaylandServer.MAIN.post(this::syncListener);
            return;
        }
        ensureContext(null);
        boolean need = listener.shouldKeepListening();
        if (need && !displayListenerRegistered && displayManager != null) {
            try {
                displayManager.registerDisplayListener(displayListener, WaylandServer.MAIN);
                displayListenerRegistered = true;
                refreshAvailableDisplays();
            } catch (Throwable t) {
                Log.w(WaylandServer.TAG, "registerDisplayListener failed: " + t);
            }
        } else if (!need && displayListenerRegistered && displayManager != null) {
            displayListenerRegistered = false;
            try {
                displayManager.unregisterDisplayListener(displayListener);
            } catch (Throwable ignored) {}
        }
    }

    @SuppressWarnings("deprecation")
    ExternalDisplayLogic.DisplaySpec buildDisplaySpec(Display d, boolean fromPresentationQuery) {
        if (d == null) return null;
        int id = d.getDisplayId();
        if (id == Display.DEFAULT_DISPLAY || id == Display.INVALID_DISPLAY) return null;
        boolean valid = d.isValid();
        int flags = d.getFlags();
        boolean isPrivate = (flags & Display.FLAG_PRIVATE) != 0;
        boolean isPresentation = fromPresentationQuery || (flags & Display.FLAG_PRESENTATION) != 0;
        String name = d.getName();

        DisplayMetrics dm = new DisplayMetrics();
        try {
            d.getRealMetrics(dm);
        } catch (Throwable ignored) {}
        int physW = dm.widthPixels;
        int physH = dm.heightPixels;
        if (physW <= 0 || physH <= 0) {
            Display.Mode mode = d.getMode();
            if (mode != null && mode.getPhysicalWidth() > 0 && mode.getPhysicalHeight() > 0) {
                physW = mode.getPhysicalWidth();
                physH = mode.getPhysicalHeight();
            }
        }
        ViewportLayoutLogic.DisplayRefreshChoice refreshChoice = WaylandServer.queryDisplayRefresh(d);
        float refreshHz = refreshChoice.refreshHz;
        float density = ExternalDisplayLogic.sanitizeExternalDensity(dm.density);
        return new ExternalDisplayLogic.DisplaySpec(
            id, name, physW, physH, refreshHz, density, dm.xdpi, dm.ydpi,
            isPresentation, valid, isPrivate);
    }

    void refreshAvailableDisplays() {
        ensureContext(null);
        if (displayManager == null) {
            availableDisplays = Collections.emptyList();
            return;
        }
        try {
            Display[] raw = displayManager.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION);
            if (raw == null || raw.length == 0) {
                availableDisplays = Collections.emptyList();
                return;
            }
            List<ExternalDisplayLogic.DisplaySpec> out = new ArrayList<>(raw.length);
            for (Display d : raw) {
                ExternalDisplayLogic.DisplaySpec spec = buildDisplaySpec(d, true);
                if (ExternalDisplayLogic.isUsableExternalDisplay(spec)) {
                    out.add(spec);
                }
            }
            availableDisplays = out.isEmpty() ? Collections.emptyList() : Collections.unmodifiableList(out);
        } catch (Throwable t) {
            Log.w(WaylandServer.TAG, "Querying presentation displays failed: " + t);
        }
    }

    boolean hasAvailableDisplay() {
        return !availableDisplays.isEmpty();
    }

    ExternalDisplayLogic.DisplaySpec getPrimaryAvailableDisplay() {
        return ExternalDisplayLogic.selectBestDisplay(availableDisplays, Display.INVALID_DISPLAY);
    }

    ExternalDisplayLogic.DisplaySpec selectBestDisplay(int preferredDisplayId) {
        return ExternalDisplayLogic.selectBestDisplay(availableDisplays, preferredDisplayId);
    }

    ExternalDisplayLogic.DisplaySpec findAvailableDisplay(int displayId) {
        for (ExternalDisplayLogic.DisplaySpec spec : availableDisplays) {
            if (spec.displayId == displayId) return spec;
        }
        return null;
    }

    Display getValidDisplay(int displayId) {
        if (displayManager == null || displayId == Display.INVALID_DISPLAY) return null;
        Display d = displayManager.getDisplay(displayId);
        return (d != null && d.isValid()) ? d : null;
    }

    boolean isDisplayValid(int displayId) {
        return getValidDisplay(displayId) != null;
    }
}
