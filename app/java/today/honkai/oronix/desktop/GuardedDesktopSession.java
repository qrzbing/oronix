package today.honkai.oronix.desktop;

import java.nio.ByteBuffer;
import java.util.function.LongSupplier;
import today.honkai.oronix.desktop.spi.DesktopAppEntry;
import today.honkai.oronix.desktop.spi.DesktopFrameOut;
import today.honkai.oronix.desktop.spi.DesktopHost;
import today.honkai.oronix.desktop.spi.DesktopHostInfo;
import today.honkai.oronix.desktop.spi.DesktopSession;
import today.honkai.oronix.desktop.spi.DesktopWindowMeta;

/**
 * Full-boundary {@link Throwable}-isolating wrapper for {@link DesktopSession} (plus
 * {@code sessionGen}-fenced {@link GuardedHost} for reverse plugin -> host calls).
 *
 * <p>Catches all {@link Throwable}s (including {@link Error} / {@link LinkageError} /
 * {@link OutOfMemoryError} / {@link RuntimeException}), rate-limits error logs, notifies the
 * fault callback to update persistent circuit-breaker state, triggers controlled Rootless 1:1
 * fallback via {@link DesktopHost#requestExitDesktop(int, String)}, and validates/normalizes
 * every emitted {@link DesktopFrameOut} via {@link DesktopSpiLogic.FrameNormalizer}.</p>
 *
 * <p>100% pure JVM with zero {@code android.*} dependencies.</p>
 */
public final class GuardedDesktopSession implements DesktopSession {
    public static final int MAX_STACK_FRAMES = 12;
    public static final long LOG_THROTTLE_WINDOW_MS = 1000L;
    public static final int LOG_THROTTLE_BURST = 8;

    public interface FaultListener {
        void onPluginFault(
            long sessionGen, String methodName, Throwable error, boolean fatalError, String summary);
    }

    public interface GenerationFence {
        boolean isSessionGenActive(long sessionGen);
    }

    private final DesktopSession delegate;
    private final DesktopHost host;
    private final long sessionGen;
    private final DesktopSpiLogic.OverlayTexturePool overlayPool;
    private final DesktopSpiLogic.FrameNormalizer frameNormalizer = new DesktopSpiLogic.FrameNormalizer();
    private final FaultListener faultListener;
    private final LongSupplier clockMs;

    private volatile boolean tripped = false;
    private volatile boolean destroyed = false;
    private volatile boolean exitRequested = false;
    private volatile boolean firstFrameCompleted = false;
    private volatile String lastFaultSummary = "";
    private int canvasW = 0;
    private int canvasH = 0;

    private long logWindowStartMs = 0L;
    private int logWindowCount = 0;
    private int logSuppressedCount = 0;

    public GuardedDesktopSession(
            DesktopSession delegate,
            DesktopHost host,
            long sessionGen,
            DesktopSpiLogic.OverlayTexturePool overlayPool,
            FaultListener faultListener) {
        this(delegate, host, sessionGen, overlayPool, faultListener, System::currentTimeMillis);
    }

    public GuardedDesktopSession(
            DesktopSession delegate,
            DesktopHost host,
            long sessionGen,
            DesktopSpiLogic.OverlayTexturePool overlayPool,
            FaultListener faultListener,
            LongSupplier clockMs) {
        this.delegate = delegate;
        this.host = host;
        this.sessionGen = sessionGen;
        this.overlayPool = overlayPool;
        this.faultListener = faultListener;
        this.clockMs = clockMs != null ? clockMs : System::currentTimeMillis;
        if (delegate == null) {
            this.tripped = true;
        }
    }

    public long getSessionGen() {
        return sessionGen;
    }

    public boolean isTripped() {
        return tripped;
    }

    public boolean isDestroyed() {
        return destroyed;
    }

    public boolean hasFirstFrameCompleted() {
        return firstFrameCompleted;
    }

    public String getLastFaultSummary() {
        return lastFaultSummary;
    }

    public DesktopSpiLogic.FrameNormalizer getFrameNormalizer() {
        return frameNormalizer;
    }

    public void setCanvasSize(int widthPx, int heightPx) {
        this.canvasW = Math.max(0, widthPx);
        this.canvasH = Math.max(0, heightPx);
    }

    /* ======================== 1. DISPLAY & ENVIRONMENT ======================== */

    @Override
    public void onDisplayChanged(DesktopHostInfo info) {
        if (info != null) {
            this.canvasW = Math.max(0, info.widthPx);
            this.canvasH = Math.max(0, info.heightPx);
        }
        if (tripped || destroyed) return;
        try {
            delegate.onDisplayChanged(info);
        } catch (Throwable t) {
            handleFault("onDisplayChanged", t);
        }
    }

    @Override
    public void onInsetsChanged(
            int safeLeftPx, int safeTopPx, int safeRightPx, int safeBottomPx,
            int imeBottomPx, boolean imeVisible) {
        if (tripped || destroyed) return;
        try {
            delegate.onInsetsChanged(
                safeLeftPx, safeTopPx, safeRightPx, safeBottomPx, imeBottomPx, imeVisible);
        } catch (Throwable t) {
            handleFault("onInsetsChanged", t);
        }
    }

    @Override
    public void onThemeChanged(boolean darkTheme, String localeTag) {
        if (tripped || destroyed) return;
        try {
            delegate.onThemeChanged(darkTheme, localeTag);
        } catch (Throwable t) {
            handleFault("onThemeChanged", t);
        }
    }

    @Override
    public void onTrimMemory(int level) {
        if (tripped || destroyed) return;
        try {
            delegate.onTrimMemory(level);
        } catch (Throwable t) {
            handleFault("onTrimMemory", t);
        }
    }

    /* ======================== 2. WINDOW & PROTOCOL LIFECYCLE ======================== */

    @Override
    public void onWindowOpened(DesktopWindowMeta meta) {
        if (tripped || destroyed) return;
        try {
            delegate.onWindowOpened(meta);
        } catch (Throwable t) {
            handleFault("onWindowOpened", t);
        }
    }

    @Override
    public void onWindowMetaChanged(DesktopWindowMeta meta) {
        if (tripped || destroyed) return;
        try {
            delegate.onWindowMetaChanged(meta);
        } catch (Throwable t) {
            handleFault("onWindowMetaChanged", t);
        }
    }

    @Override
    public void onWindowClientSizeChanged(int winId, int clientW, int clientH) {
        if (tripped || destroyed) return;
        try {
            delegate.onWindowClientSizeChanged(winId, clientW, clientH);
        } catch (Throwable t) {
            handleFault("onWindowClientSizeChanged", t);
        }
    }

    @Override
    public void onWindowClosed(int winId) {
        if (tripped || destroyed) return;
        try {
            delegate.onWindowClosed(winId);
        } catch (Throwable t) {
            handleFault("onWindowClosed", t);
        }
    }

    @Override
    public void onWindowActivateRequested(int winId) {
        if (tripped || destroyed) return;
        try {
            delegate.onWindowActivateRequested(winId);
        } catch (Throwable t) {
            handleFault("onWindowActivateRequested", t);
        }
    }

    @Override
    public void onWindowDecorationChanged(
            int winId, boolean bound, int clientReqMode, int activeMode) {
        if (tripped || destroyed) return;
        try {
            delegate.onWindowDecorationChanged(winId, bound, clientReqMode, activeMode);
        } catch (Throwable t) {
            handleFault("onWindowDecorationChanged", t);
        }
    }

    @Override
    public void onWindowToplevelRequest(int winId, int reqKind, int arg0, int arg1) {
        if (tripped || destroyed) return;
        try {
            delegate.onWindowToplevelRequest(winId, reqKind, arg0, arg1);
        } catch (Throwable t) {
            handleFault("onWindowToplevelRequest", t);
        }
    }

    @Override
    public void onWindowLimitsChanged(int winId, int minWLog, int minHLog, int maxWLog, int maxHLog) {
        if (tripped || destroyed) return;
        try {
            delegate.onWindowLimitsChanged(winId, minWLog, minHLog, maxWLog, maxHLog);
        } catch (Throwable t) {
            handleFault("onWindowLimitsChanged", t);
        }
    }

    @Override
    public void onPopupOpened(int winId, int popupId, int relXPx, int relYPx, int wPx, int hPx) {
        if (tripped || destroyed) return;
        try {
            delegate.onPopupOpened(winId, popupId, relXPx, relYPx, wPx, hPx);
        } catch (Throwable t) {
            handleFault("onPopupOpened", t);
        }
    }

    @Override
    public void onPopupClosed(int winId, int popupId) {
        if (tripped || destroyed) return;
        try {
            delegate.onPopupClosed(winId, popupId);
        } catch (Throwable t) {
            handleFault("onPopupClosed", t);
        }
    }

    @Override
    public void onImeStateChanged(int winId, boolean active, int hint, int purpose) {
        if (tripped || destroyed) return;
        try {
            delegate.onImeStateChanged(winId, active, hint, purpose);
        } catch (Throwable t) {
            handleFault("onImeStateChanged", t);
        }
    }

    @Override
    public void onImeCursorChanged(int winId, int xPx, int yPx, int wPx, int hPx) {
        if (tripped || destroyed) return;
        try {
            delegate.onImeCursorChanged(winId, xPx, yPx, wPx, hPx);
        } catch (Throwable t) {
            handleFault("onImeCursorChanged", t);
        }
    }

    @Override
    public void onPointerLockChanged(int winId, boolean locked) {
        if (tripped || destroyed) return;
        try {
            delegate.onPointerLockChanged(winId, locked);
        } catch (Throwable t) {
            handleFault("onPointerLockChanged", t);
        }
    }

    @Override
    public void onAppCatalogChanged() {
        if (tripped || destroyed) return;
        try {
            delegate.onAppCatalogChanged();
        } catch (Throwable t) {
            handleFault("onAppCatalogChanged", t);
        }
    }

    /* ======================== 3. 120HZ FRAME EMISSION & VALIDATION ======================== */

    @Override
    public void onFrame(long nowNs, DesktopFrameOut out) {
        if (out == null) return;
        out.reset();
        if (tripped || destroyed) {
            out.skipComposite = true;
            return;
        }
        try {
            delegate.onFrame(nowNs, out);
        } catch (Throwable t) {
            out.reset();
            out.skipComposite = true;
            handleFault("onFrame", t);
            return;
        }
        int validLayers = frameNormalizer.prepareFrame(out, canvasW, canvasH, overlayPool);
        if (frameNormalizer.droppedLayerCount() > 0) {
            logThrottled(DesktopHost.LOG_WARN, "DesktopGuard",
                "Dropped " + frameNormalizer.droppedLayerCount()
                    + " invalid/over-quota layer(s) in onFrame (kept=" + validLayers + ")");
        }
        firstFrameCompleted = true;
    }

    /* ======================== 4. INPUT ROUTING ======================== */

    @Override
    public boolean onTouchEvent(
            int action, int actionIndex, int pointerCount,
            int[] pointerIds, float[] xs, float[] ys, long eventTimeMs) {
        if (tripped || destroyed) return false;
        try {
            return delegate.onTouchEvent(action, actionIndex, pointerCount, pointerIds, xs, ys, eventTimeMs);
        } catch (Throwable t) {
            handleFault("onTouchEvent", t);
            return false;
        }
    }

    @Override
    public boolean onPointerEvent(
            int kind, long eventTimeMs, float x, float y,
            float dx, float dy, int buttonOrFlags, int buttonState, int metaState) {
        if (tripped || destroyed) return false;
        try {
            return delegate.onPointerEvent(kind, eventTimeMs, x, y, dx, dy, buttonOrFlags, buttonState, metaState);
        } catch (Throwable t) {
            handleFault("onPointerEvent", t);
            return false;
        }
    }

    @Override
    public boolean onPointerGesture(
            int kind, int phase, long eventTimeMs, int fingers,
            float x, float y, float dx, float dy, float scale, float rotation) {
        if (tripped || destroyed) return false;
        try {
            return delegate.onPointerGesture(kind, phase, eventTimeMs, fingers, x, y, dx, dy, scale, rotation);
        } catch (Throwable t) {
            handleFault("onPointerGesture", t);
            return false;
        }
    }

    @Override
    public boolean onStylusEvent(
            int kind, int toolKind, long eventTimeMs,
            float x, float y, float pressure, float distance,
            float tiltXDeg, float tiltYDeg, int buttons) {
        if (tripped || destroyed) return false;
        try {
            return delegate.onStylusEvent(
                kind, toolKind, eventTimeMs, x, y, pressure, distance, tiltXDeg, tiltYDeg, buttons);
        } catch (Throwable t) {
            handleFault("onStylusEvent", t);
            return false;
        }
    }

    @Override
    public boolean onKeyEvent(
            int action, int evdevKey, int effMods, int lockedMods,
            int repeatCount, long eventTimeMs, boolean fromKeyBridge, boolean syntheticRelease) {
        if (tripped || destroyed) return false;
        try {
            return delegate.onKeyEvent(
                action, evdevKey, effMods, lockedMods, repeatCount, eventTimeMs, fromKeyBridge, syntheticRelease);
        } catch (Throwable t) {
            handleFault("onKeyEvent", t);
            return false;
        }
    }

    @Override
    public boolean onBackRequested() {
        if (tripped || destroyed) return false;
        try {
            return delegate.onBackRequested();
        } catch (Throwable t) {
            handleFault("onBackRequested", t);
            return false;
        }
    }

    @Override
    public int onDragHitTest(int dndAction, float canvasX, float canvasY, float[] outLocalXY) {
        if (tripped || destroyed) return 0;
        try {
            return delegate.onDragHitTest(dndAction, canvasX, canvasY, outLocalXY);
        } catch (Throwable t) {
            handleFault("onDragHitTest", t);
            return 0;
        }
    }

    /* ======================== 5. LIFECYCLE ======================== */

    @Override
    public void onResume() {
        if (tripped || destroyed) return;
        try {
            delegate.onResume();
        } catch (Throwable t) {
            handleFault("onResume", t);
        }
    }

    @Override
    public void onPause() {
        if (tripped || destroyed) return;
        try {
            delegate.onPause();
        } catch (Throwable t) {
            handleFault("onPause", t);
        }
    }

    @Override
    public void onDestroy() {
        if (destroyed) return;
        destroyed = true;
        if (delegate == null) return;
        try {
            delegate.onDestroy();
        } catch (Throwable t) {
            logThrottled(DesktopHost.LOG_ERROR, "DesktopGuard",
                "Exception in onDestroy: " + formatThrowableSummary("onDestroy", t));
        }
    }

    /* ======================== FAULT ISOLATION & LOGGING ======================== */

    private void handleFault(String methodName, Throwable t) {
        if (tripped) return;
        tripped = true;
        boolean fatal = (t instanceof Error);
        String summary = formatThrowableSummary(methodName, t);
        lastFaultSummary = summary;

        String detailed = formatThrowableWithStack(methodName, t);
        logThrottled(DesktopHost.LOG_ERROR, "DesktopGuard", detailed);

        if (faultListener != null) {
            try {
                faultListener.onPluginFault(sessionGen, methodName, t, fatal, summary);
            } catch (Throwable ignored) {}
        }

        if (!destroyed) {
            destroyed = true;
            if (delegate != null) {
                try {
                    delegate.onDestroy();
                } catch (Throwable ignored) {}
            }
        }

        if (!exitRequested && host != null) {
            exitRequested = true;
            try {
                host.requestExitDesktop(DesktopHost.EXIT_FALLBACK_ROOTLESS, summary);
            } catch (Throwable ignored) {}
        }
    }

    private void logThrottled(int level, String tag, String msg) {
        long now = clockMs.getAsLong();
        boolean emit = false;
        int suppressed = 0;
        synchronized (this) {
            if (logWindowStartMs == 0L || now < logWindowStartMs
                    || (now - logWindowStartMs) >= LOG_THROTTLE_WINDOW_MS) {
                suppressed = logSuppressedCount;
                logSuppressedCount = 0;
                logWindowStartMs = now;
                logWindowCount = 1;
                emit = true;
            } else if (logWindowCount < LOG_THROTTLE_BURST) {
                logWindowCount++;
                emit = true;
            } else {
                logSuppressedCount++;
            }
        }
        if (!emit || host == null) return;
        try {
            String outMsg = suppressed > 0
                ? (msg + " (+" + suppressed + " suppressed)")
                : msg;
            host.log(level, tag, outMsg);
        } catch (Throwable ignored) {}
    }

    public static String formatThrowableSummary(String methodName, Throwable t) {
        if (t == null) return methodName + ": unknown error";
        String cls = t.getClass().getSimpleName();
        if (cls.isEmpty()) cls = t.getClass().getName();
        String msg = t.getMessage();
        String combined = (msg != null && !msg.trim().isEmpty())
            ? (methodName + ": " + cls + ": " + msg.trim())
            : (methodName + ": " + cls);
        return DesktopPluginLogic.sanitizeError(combined, methodName + ": " + cls);
    }

    public static String formatThrowableWithStack(String methodName, Throwable t) {
        StringBuilder sb = new StringBuilder(256);
        sb.append(formatThrowableSummary(methodName, t));
        if (t != null) {
            StackTraceElement[] frames = t.getStackTrace();
            if (frames != null) {
                int limit = Math.min(frames.length, MAX_STACK_FRAMES);
                for (int i = 0; i < limit; i++) {
                    sb.append("\n  at ").append(frames[i]);
                }
            }
        }
        return sb.toString();
    }

    /**
     * {@code sessionGen}-fenced reverse proxy protecting {@link DesktopHost} from stale plugin
     * callbacks, over-quota overlay uploads, invalid pref keys, and log flooding.
     */
    public static final class GuardedHost implements DesktopHost {
        private final DesktopHost delegate;
        private final long sessionGen;
        private final GenerationFence fence;
        private final DesktopSpiLogic.OverlayTexturePool overlayPool;
        private final LongSupplier clockMs;

        private final Object logLock = new Object();
        private long logWindowStartMs = 0L;
        private int logWindowCount = 0;

        public GuardedHost(
                DesktopHost delegate,
                long sessionGen,
                GenerationFence fence,
                DesktopSpiLogic.OverlayTexturePool overlayPool) {
            this(delegate, sessionGen, fence, overlayPool, System::currentTimeMillis);
        }

        public GuardedHost(
                DesktopHost delegate,
                long sessionGen,
                GenerationFence fence,
                DesktopSpiLogic.OverlayTexturePool overlayPool,
                LongSupplier clockMs) {
            this.delegate = delegate;
            this.sessionGen = sessionGen;
            this.fence = fence;
            this.overlayPool = overlayPool != null ? overlayPool : new DesktopSpiLogic.OverlayTexturePool();
            this.clockMs = clockMs != null ? clockMs : System::currentTimeMillis;
        }

        public boolean isActive() {
            return delegate != null && (fence == null || fence.isSessionGenActive(sessionGen));
        }

        public DesktopSpiLogic.OverlayTexturePool getOverlayPool() {
            return overlayPool;
        }

        @Override
        public void configureWindow(int winId, int logicalW, int logicalH, int scale120, int stateFlags) {
            if (!isActive() || winId <= 0) return;
            delegate.configureWindow(winId, Math.max(0, logicalW), Math.max(0, logicalH), scale120, stateFlags);
        }

        @Override
        public void setWindowFocus(int winId, boolean focused) {
            if (!isActive() || winId <= 0) return;
            delegate.setWindowFocus(winId, focused);
        }

        @Override
        public void requestCloseWindow(int winId) {
            if (!isActive() || winId <= 0) return;
            delegate.requestCloseWindow(winId);
        }

        @Override
        public boolean dismissPopups(int winId) {
            return isActive() && winId > 0 && delegate.dismissPopups(winId);
        }

        @Override
        public void setWindowRefreshRate(int winId, float refreshHz) {
            if (!isActive() || winId <= 0 || !Float.isFinite(refreshHz) || refreshHz <= 0f) return;
            delegate.setWindowRefreshRate(winId, refreshHz);
        }

        @Override
        public void routePointer(int winId, int popupId, int kind, int timeMs, float localX, float localY, int arg) {
            if (!isActive() || winId <= 0) return;
            delegate.routePointer(winId, Math.max(0, popupId), kind, timeMs, localX, localY, arg);
        }

        @Override
        public void routePointerRelative(int winId, float dx, float dy, long timeUs) {
            if (!isActive() || winId <= 0) return;
            delegate.routePointerRelative(winId, dx, dy, timeUs);
        }

        @Override
        public void routePointerGesture(
                int winId, int popupId, int kind, int phase, int timeMs, int fingers,
                float localX, float localY, float dx, float dy, float scale, float rotation) {
            if (!isActive() || winId <= 0) return;
            delegate.routePointerGesture(
                winId, Math.max(0, popupId), kind, phase, timeMs, fingers,
                localX, localY, dx, dy, scale, rotation);
        }

        @Override
        public void unlockPointer(int winId) {
            if (!isActive() || winId <= 0) return;
            delegate.unlockPointer(winId);
        }

        @Override
        public void routeTouch(
                int winId, int popupId, int kind, int timeMs, int pointerId, float localX, float localY) {
            if (!isActive() || winId <= 0) return;
            delegate.routeTouch(winId, Math.max(0, popupId), kind, timeMs, pointerId, localX, localY);
        }

        @Override
        public void routeStylus(
                int winId, int popupId, int kind, int toolKind, int timeMs,
                float localX, float localY, float pressure, float distance,
                float tiltXDeg, float tiltYDeg, int buttons) {
            if (!isActive() || winId <= 0) return;
            delegate.routeStylus(
                winId, Math.max(0, popupId), kind, toolKind, timeMs,
                localX, localY, pressure, distance, tiltXDeg, tiltYDeg, buttons);
        }

        @Override
        public void routeKey(
                int winId, int timeMs, int evdevKey, int state, int modsDepressed, int modsLocked) {
            if (!isActive() || winId <= 0) return;
            delegate.routeKey(winId, timeMs, evdevKey, state, modsDepressed, modsLocked);
        }

        @Override
        public void setVirtualModifiers(int winId, int virtMask) {
            if (!isActive() || winId <= 0) return;
            delegate.setVirtualModifiers(winId, virtMask);
        }

        @Override
        public void updateCursor(int targetWinId, float canvasXPx, float canvasYPx, int cursorShape, boolean visible) {
            if (!isActive()) return;
            delegate.updateCursor(targetWinId, canvasXPx, canvasYPx, cursorShape, visible);
        }

        @Override
        public void setImeTargetWindow(int winId) {
            if (!isActive()) return;
            delegate.setImeTargetWindow(Math.max(0, winId));
        }

        @Override
        public void requestShowIme(int winId) {
            if (!isActive() || winId <= 0) return;
            delegate.requestShowIme(winId);
        }

        @Override
        public void requestHideIme() {
            if (!isActive()) return;
            delegate.requestHideIme();
        }

        @Override
        public int uploadOverlayTexture(int texId, int width, int height, ByteBuffer rgbaPremul, int strideBytes) {
            if (!isActive() || rgbaPremul == null) return 0;
            boolean wasAllocated = texId > 0 && overlayPool.isAllocated(texId);
            int prevW = wasAllocated ? overlayPool.getWidth(texId) : 0;
            int prevH = wasAllocated ? overlayPool.getHeight(texId) : 0;
            int assigned = overlayPool.allocateOrReplace(
                texId, width, height, strideBytes, rgbaPremul.remaining());
            if (assigned <= 0) return 0;
            int uploaded = delegate.uploadOverlayTexture(assigned, width, height, rgbaPremul, strideBytes);
            if (uploaded <= 0) {
                if (!wasAllocated) {
                    overlayPool.release(assigned);
                } else if (prevW > 0 && prevH > 0) {
                    overlayPool.allocateOrReplace(assigned, prevW, prevH, prevW * 4, prevW * prevH * 4);
                }
                return 0;
            }
            return assigned;
        }

        @Override
        public boolean updateOverlayTextureRect(
                int texId, int dirtyX, int dirtyY, int dirtyW, int dirtyH,
                ByteBuffer rgbaPremul, int strideBytes) {
            if (!isActive() || rgbaPremul == null) return false;
            if (!overlayPool.validateDirtyRectUpdate(
                    texId, dirtyX, dirtyY, dirtyW, dirtyH, strideBytes, rgbaPremul.remaining())) {
                return false;
            }
            return delegate.updateOverlayTextureRect(
                texId, dirtyX, dirtyY, dirtyW, dirtyH, rgbaPremul, strideBytes);
        }

        @Override
        public int uploadOverlayTextureInts(
                int texId, int width, int height,
                int[] pixels, int offset, int stridePx, int pixelFormat) {
            if (!isActive() || pixels == null || offset < 0 || stridePx <= 0 || offset >= pixels.length) {
                return 0;
            }
            int remBytes = (pixels.length - offset) * 4;
            int strideBytes = stridePx * 4;
            if (strideBytes <= 0) return 0;
            boolean wasAllocated = texId > 0 && overlayPool.isAllocated(texId);
            int prevW = wasAllocated ? overlayPool.getWidth(texId) : 0;
            int prevH = wasAllocated ? overlayPool.getHeight(texId) : 0;
            int assigned = overlayPool.allocateOrReplace(texId, width, height, strideBytes, remBytes);
            if (assigned <= 0) return 0;
            int uploaded = delegate.uploadOverlayTextureInts(
                assigned, width, height, pixels, offset, stridePx, pixelFormat);
            if (uploaded <= 0) {
                if (!wasAllocated) {
                    overlayPool.release(assigned);
                } else if (prevW > 0 && prevH > 0) {
                    overlayPool.allocateOrReplace(assigned, prevW, prevH, prevW * 4, prevW * prevH * 4);
                }
                return 0;
            }
            return assigned;
        }

        @Override
        public void releaseOverlayTexture(int texId) {
            if (!isActive()) return;
            if (overlayPool.release(texId)) {
                delegate.releaseOverlayTexture(texId);
            }
        }

        @Override
        public void openAppLauncher() {
            if (!isActive()) return;
            delegate.openAppLauncher();
        }

        @Override
        public DesktopAppEntry[] listLaunchableApps() {
            if (!isActive()) return new DesktopAppEntry[0];
            DesktopAppEntry[] res = delegate.listLaunchableApps();
            return res != null ? res : new DesktopAppEntry[0];
        }

        @Override
        public boolean launchApp(String instanceId, String appKey) {
            return isActive() && delegate.launchApp(instanceId, appKey);
        }

        @Override
        public boolean readWindowIconRgba(int winId, ByteBuffer dstRgba, int maxW, int maxH, int[] outWH) {
            if (!isActive() || winId <= 0 || dstRgba == null || maxW <= 0 || maxH <= 0
                    || outWH == null || outWH.length < 2) {
                return false;
            }
            return delegate.readWindowIconRgba(winId, dstRgba, maxW, maxH, outWH);
        }

        @Override
        public void requestFrame() {
            if (!isActive()) return;
            delegate.requestFrame();
        }

        @Override
        public void setPreferredRefreshRate(float hz) {
            if (!isActive() || !Float.isFinite(hz) || hz <= 0f) return;
            delegate.setPreferredRefreshRate(hz);
        }

        @Override
        public void performHapticFeedback(int hapticType) {
            if (!isActive()) return;
            delegate.performHapticFeedback(hapticType);
        }

        @Override
        public String getPluginPref(String key, String defaultValue) {
            if (!isActive() || !DesktopPluginLogic.isValidPluginPrefKey(key)) return defaultValue;
            return delegate.getPluginPref(key, defaultValue);
        }

        @Override
        public void putPluginPref(String key, String value) {
            if (!isActive() || !DesktopPluginLogic.isValidPluginPrefKey(key)) return;
            if (value == null) {
                delegate.removePluginPref(key);
                return;
            }
            if (!DesktopPluginLogic.isValidPluginPrefValue(value)) return;
            delegate.putPluginPref(key, value);
        }

        @Override
        public void removePluginPref(String key) {
            if (!isActive() || !DesktopPluginLogic.isValidPluginPrefKey(key)) return;
            delegate.removePluginPref(key);
        }

        @Override
        public void log(int level, String tag, String message) {
            if (!isActive() || message == null) return;
            long now = clockMs.getAsLong();
            synchronized (logLock) {
                if (logWindowStartMs == 0L || now < logWindowStartMs
                        || (now - logWindowStartMs) >= LOG_THROTTLE_WINDOW_MS) {
                    logWindowStartMs = now;
                    logWindowCount = 1;
                } else if (logWindowCount < LOG_THROTTLE_BURST) {
                    logWindowCount++;
                } else {
                    return;
                }
            }
            delegate.log(level, tag != null ? tag : "Desktop", message);
        }

        @Override
        public void requestExitDesktop(int reason, String detail) {
            if (!isActive()) return;
            delegate.requestExitDesktop(reason, detail != null ? detail : "");
        }
    }
}
