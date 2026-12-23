package today.honkai.oronix.display;

import android.os.SystemClock;
import android.view.View;
import today.honkai.oronix.WaylandServer;

/**
 * Shared 500ms GPU/FPS HUD sampler with balanced WaylandServer HUD refcounting.
 * Allocates zero HudLogic.Tracker state and invokes zero JNI while disabled.
 */
final class HudPoller {
    static final long POLL_INTERVAL_MS = 500L;
    static final int COLOR_DOT_GPU_FAST = 0xFF4ADE80;
    static final int COLOR_DOT_GPU_WARN = 0xFFFBBF24;
    static final int COLOR_DOT_SHM      = 0xFF94A3B8;

    interface Host {
        View getScheduleView();
        int getHudWinId();
        boolean canPollHud();
        void onHudTextChanged(String text);
        void onHudToneChanged(int tone, int dotColor);
        default void onHudIdleChanged(boolean idle) {}
    }

    private final Host host;
    private final Runnable pollTask = this::onPollTick;

    private HudLogic.Tracker tracker;
    private boolean polling = false;
    private boolean hudAcquired = false;

    private String lastText = null;
    private int lastTone = -1;
    private int lastIdleState = -1;

    HudPoller(Host host) {
        this.host = host;
    }

    static int toneColor(int tone) {
        if (tone == HudLogic.TONE_GPU_FAST) return COLOR_DOT_GPU_FAST;
        if (tone == HudLogic.TONE_GPU_WARN) return COLOR_DOT_GPU_WARN;
        return COLOR_DOT_SHM;
    }

    void start(boolean resetTracker) {
        View sv = host.getScheduleView();
        if (sv == null || !host.canPollHud()) return;
        acquireHudRef();
        if (!polling) {
            polling = true;
            if (tracker == null) tracker = new HudLogic.Tracker();
            else tracker.reset();
            if (resetTracker) clearDisplayCache();
            sampleOnce();
            sv.removeCallbacks(pollTask);
            sv.postDelayed(pollTask, POLL_INTERVAL_MS);
        } else if (resetTracker) {
            if (tracker != null) tracker.reset();
            clearDisplayCache();
            sampleOnce();
        }
    }

    void stop(boolean resetTracker) {
        if (polling) {
            polling = false;
            View sv = host.getScheduleView();
            if (sv != null) sv.removeCallbacks(pollTask);
        }
        releaseHudRef();
        if (resetTracker) {
            if (tracker != null) tracker.reset();
            clearDisplayCache();
        }
    }

    private void clearDisplayCache() {
        lastText = null;
        lastTone = -1;
        lastIdleState = -1;
    }

    private void acquireHudRef() {
        if (!hudAcquired) {
            hudAcquired = true;
            WaylandServer.acquireHud();
        }
    }

    private void releaseHudRef() {
        if (hudAcquired) {
            hudAcquired = false;
            WaylandServer.releaseHud();
        }
    }

    private void onPollTick() {
        View sv = host.getScheduleView();
        if (!polling || sv == null || !host.canPollHud()) {
            polling = false;
            return;
        }
        sampleOnce();
        if (polling && host.canPollHud()) {
            sv.postDelayed(pollTask, POLL_INTERVAL_MS);
        }
    }

    private void sampleOnce() {
        int winId = host.getHudWinId();
        if (winId <= 0) return;
        long packed = WaylandServer.windowHudStats(winId);
        if (tracker == null) tracker = new HudLogic.Tracker();
        HudLogic.Sample s = tracker.sample(packed, SystemClock.elapsedRealtime());
        if (s == null) return;
        String text = HudLogic.formatBadge(s);
        if (!text.equals(lastText)) {
            lastText = text;
            host.onHudTextChanged(text);
        }
        if (s.tone != lastTone) {
            lastTone = s.tone;
            host.onHudToneChanged(s.tone, toneColor(s.tone));
        }
        int idleState = s.idle ? 1 : 0;
        if (idleState != lastIdleState) {
            lastIdleState = idleState;
            host.onHudIdleChanged(s.idle);
        }
    }
}
