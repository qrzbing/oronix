package today.honkai.oronix.desktop;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import today.honkai.oronix.desktop.DesktopSpiLogic.FrameNormalizer;
import today.honkai.oronix.desktop.DesktopSpiLogic.OverlayTexturePool;
import today.honkai.oronix.desktop.spi.DesktopFrameOut;
import today.honkai.oronix.desktop.spi.DesktopHost;
import today.honkai.oronix.desktop.spi.DesktopHostInfo;
import today.honkai.oronix.desktop.spi.DesktopLayerSpec;
import today.honkai.oronix.desktop.spi.DesktopSession;
import today.honkai.oronix.desktop.spi.DesktopSpiVersion;
import today.honkai.oronix.desktop.spi.DesktopWindowMeta;

public final class DesktopSpiLogicTest {
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    private static void checkFloat(float actual, float expected, String msg) {
        if (Float.compare(actual, expected) != 0) {
            throw new AssertionError("FAIL: " + msg + " (expected=" + expected + ", actual=" + actual + ")");
        }
        passed++;
    }

    private static void testFrameMonotonicZeroCopyAndStableSort() {
        OverlayTexturePool pool = new OverlayTexturePool();
        int tex1 = pool.allocateOrReplace(0, 100, 40, 400, 100 * 40 * 4);
        check(tex1 == 1, "pool allocated tex1=1");

        DesktopFrameOut out = new DesktopFrameOut();
        out.pushSolidRect(DesktopLayerSpec.Z_WALLPAPER_BASE, DesktopLayerSpec.FLAG_OPAQUE,
            0xFF101010, 0, 0f, 0f, 0f, 2560f, 1600f, 0f, 0f, 0f, 0f, 0f, 1f);
        out.pushWindow(10, DesktopLayerSpec.Z_WINDOW_BASE, DesktopLayerSpec.FLAG_CLIP_ROUNDED,
            100f, 100f, 800f, 600f, 0f, 0f, 0f, 0f, 16f, 1f, 0xFF3399FF, 2f);
        out.pushOverlayTexture(tex1, DesktopLayerSpec.Z_TASKBAR_BASE, 0,
            200f, 1500f, 600f, 80f, 0f, 0f, 1f, 1f, 0f, 0f, 0f, 0f, 12f, 0.9f, 0xFFFFFFFF);
        out.pushWindowPopups(10, 1, DesktopLayerSpec.Z_POPUP_BASE, 0, 100f, 100f, 1f, 1f, 1f);

        check(DesktopSpiLogic.isZOrderMonotonic(out), "already monotonic");

        FrameNormalizer norm = new FrameNormalizer();
        int count = norm.prepareFrame(out, 2560, 1600, pool);
        check(count == 4, "all 4 layers kept");
        check(norm.droppedLayerCount() == 0, "0 dropped");
        check(norm.usedZeroCopyFastPath(), "monotonic valid frame takes zero-copy fast path");
        check(norm.activeIntData() == out.intData, "zero-copy returns out.intData directly");
        check(norm.activeFloatData() == out.floatData, "zero-copy returns out.floatData directly");

        /* Out-of-order zOrder with equal-z stability check */
        out.reset();
        out.pushWindow(30, 3000, 0, 0f, 0f, 100f, 100f, 0f, 0f, 0f, 0f, 0f, 1f, 0, 0f);
        out.pushWindow(11, 1000, 0, 0f, 0f, 100f, 100f, 0f, 0f, 0f, 0f, 0f, 1f, 0, 0f);
        out.pushWindow(12, 1000, 0, 0f, 0f, 100f, 100f, 0f, 0f, 0f, 0f, 0f, 1f, 0, 0f);
        out.pushWindow(20, 2000, 0, 0f, 0f, 100f, 100f, 0f, 0f, 0f, 0f, 0f, 1f, 0, 0f);
        check(!DesktopSpiLogic.isZOrderMonotonic(out), "out-of-order detected");

        int sortedCount = norm.prepareFrame(out, 2560, 1600, pool);
        check(sortedCount == 4, "4 layers kept after sort");
        check(!norm.usedZeroCopyFastPath(), "non-monotonic uses scratch buffer");
        int[] si = norm.activeIntData();
        check(si[0 * DesktopFrameOut.INT_STRIDE + DesktopFrameOut.I_TARGET_ID] == 11, "stable sort [0]=11");
        check(si[1 * DesktopFrameOut.INT_STRIDE + DesktopFrameOut.I_TARGET_ID] == 12, "stable sort [1]=12");
        check(si[2 * DesktopFrameOut.INT_STRIDE + DesktopFrameOut.I_TARGET_ID] == 20, "stable sort [2]=20");
        check(si[3 * DesktopFrameOut.INT_STRIDE + DesktopFrameOut.I_TARGET_ID] == 30, "stable sort [3]=30");
    }

    private static void testFrameValidationQuotasAndSanitization() {
        OverlayTexturePool pool = new OverlayTexturePool();
        int tex1 = pool.allocateOrReplace(0, 64, 64, 256, 64 * 64 * 4);
        DesktopFrameOut out = new DesktopFrameOut();

        /* Invalid type (0) */
        DesktopLayerSpec badType = new DesktopLayerSpec();
        badType.type = 99;
        badType.dstW = 10f;
        badType.dstH = 10f;
        out.pushLayer(badType);

        /* Invalid window ID (0) */
        out.pushWindow(0, 100, 0, 0f, 0f, 100f, 100f, 0f, 0f, 0f, 0f, 0f, 1f, 0, 0f);

        /* Unallocated overlay texture ID (2) */
        out.pushOverlayTexture(2, 200, 0, 0f, 0f, 100f, 100f, 0f, 0f, 1f, 1f, 0f, 0f, 0f, 0f, 0f, 1f, 0xFFFFFFFF);

        /* NaN geometry */
        out.pushSolidRect(300, 0, 0xFFFFFFFF, 0, 0f, Float.NaN, 0f, 100f, 100f, 0f, 0f, 0f, 0f, 0f, 1f);

        /* Out-of-canvas clip rect -> empty intersection -> dropped */
        out.pushSolidRect(400, DesktopLayerSpec.FLAG_CLIP_RECT, 0xFFFFFFFF, 0, 0f,
            0f, 0f, 100f, 100f, 3000f, 0f, 100f, 100f, 0f, 1f);

        /* Valid layer with partial clip, out-of-range UV/alpha/radius/flags -> clamped & kept */
        out.pushOverlayTexture(tex1, 500, DesktopLayerSpec.FLAG_CLIP_RECT | 0xFFFF0000,
            10f, 10f, 100f, 100f,
            -0.5f, 0.8f, 1.5f, 0.2f,
            -20f, -10f, 100f, 100f,
            -5f, 2.5f, 0xFFFFFFFF);

        FrameNormalizer norm = new FrameNormalizer();
        int kept = norm.prepareFrame(out, 1920, 1080, pool);
        check(kept == 1, "only 1 valid layer kept");
        check(norm.droppedLayerCount() == 5, "5 invalid layers dropped");
        int[] ints = norm.activeIntData();
        float[] fl = norm.activeFloatData();
        check((ints[DesktopFrameOut.I_FLAGS] & ~DesktopSpiLogic.VALID_LAYER_FLAGS_MASK) == 0,
            "unknown flag bits masked off");
        checkFloat(fl[DesktopFrameOut.F_CLIP_X], 0f, "clipX clamped to 0");
        checkFloat(fl[DesktopFrameOut.F_CLIP_Y], 0f, "clipY clamped to 0");
        checkFloat(fl[DesktopFrameOut.F_CLIP_W], 80f, "clipW intersected to 80");
        checkFloat(fl[DesktopFrameOut.F_CLIP_H], 90f, "clipH intersected to 90");
        checkFloat(fl[DesktopFrameOut.F_UV_L], 0f, "uvL clamped to 0");
        checkFloat(fl[DesktopFrameOut.F_UV_R], 1f, "uvR clamped to 1");
        checkFloat(fl[DesktopFrameOut.F_UV_T], 0.8f, "uvT kept 0.8");
        checkFloat(fl[DesktopFrameOut.F_UV_B], 0.8f, "uvB clamped >= uvT");
        checkFloat(fl[DesktopFrameOut.F_CORNER_RADIUS], 0f, "negative cornerRadius clamped to 0");
        checkFloat(fl[DesktopFrameOut.F_ALPHA], 1f, "alpha > 1 clamped to 1");

        /* MAX_DESKTOP_WINDOWS (16) quota check */
        out.reset();
        for (int w = 1; w <= 18; w++) {
            out.pushWindow(w, 1000 + w, 0, 0f, 0f, 100f, 100f, 0f, 0f, 0f, 0f, 0f, 1f, 0, 0f);
        }
        /* Popup belonging to already-accepted window 1 is still accepted */
        out.pushWindowPopups(1, 7, 5000, 0, 0f, 0f, 1f, 1f, 1f);
        int keptWins = norm.prepareFrame(out, 1920, 1080, pool);
        check(keptWins == 17, "16 windows + 1 popup of existing window kept (17th & 18th dropped)");
        check(norm.droppedLayerCount() == 2, "2 over-quota windows dropped");
    }

    private static void testOverlayTexturePoolQuotasAndBounds() {
        OverlayTexturePool pool = new OverlayTexturePool();

        /* Dimension and single-texture 16 MiB cap */
        check(DesktopSpiLogic.computeTextureBytes(4096, 1024) == DesktopSpiVersion.MAX_OVERLAY_SINGLE_BYTES,
            "4096x1024 == 16 MiB");
        check(DesktopSpiLogic.computeTextureBytes(4097, 1) == -1L, "width > 4096 rejected");
        check(DesktopSpiLogic.computeTextureBytes(4096, 4096) == -1L, "4096x4096 (64 MiB) > 16 MiB rejected");

        /* Exact stride math: last row only needs width * 4 bytes */
        check(DesktopSpiLogic.validatePixelBufferBounds(100 + 40, 10, 2, 100),
            "2 rows stride=100 rowBytes=40 needs 140 bytes");
        check(!DesktopSpiLogic.validatePixelBufferBounds(139, 10, 2, 100),
            "139 bytes insufficient for 2 rows stride=100 rowBytes=40");
        check(!DesktopSpiLogic.validatePixelBufferBounds(1000, 10, 2, 36),
            "stride < width * 4 rejected");

        /* Allocate two 16 MiB textures -> fills 32 MiB VRAM cap */
        int t1 = pool.allocateOrReplace(0, 2048, 2048, 2048 * 4, 2048 * 2048 * 4);
        int t2 = pool.allocateOrReplace(0, 4096, 1024, 4096 * 4, 4096 * 1024 * 4);
        check(t1 == 1 && t2 == 2, "allocated t1=1, t2=2");
        check(pool.getTotalVramBytes() == DesktopSpiVersion.MAX_OVERLAY_VRAM_BYTES, "VRAM at 32 MiB");

        /* Third allocation fails quota */
        check(pool.allocateOrReplace(0, 1, 1, 4, 4) == 0, "33rd MiB allocation rejected");

        /* Unallocated ID replace rejected (host allocates IDs) */
        check(pool.allocateOrReplace(5, 1, 1, 4, 4) == 0, "replace unallocated texId=5 rejected");

        /* Shrink t1 in-place -> frees VRAM headroom */
        check(pool.allocateOrReplace(t1, 100, 100, 400, 100 * 100 * 4) == t1, "in-place shrink succeeds");
        check(pool.getWidth(t1) == 100 && pool.getHeight(t1) == 100, "t1 dimensions updated");

        /* Dirty rect validation against t1 (100x100) */
        int fullStride = 100 * 4;
        int subRem = (9 * fullStride) + (20 * 4);
        check(pool.validateDirtyRectUpdate(t1, 80, 90, 20, 10, fullStride, subRem),
            "exact edge dirtyRect with full-tex stride allowed");
        check(!pool.validateDirtyRectUpdate(t1, 81, 90, 20, 10, fullStride, subRem),
            "dirtyX + dirtyW > width rejected");
        check(!pool.validateDirtyRectUpdate(t1, 80, 91, 20, 10, fullStride, subRem),
            "dirtyY + dirtyH > height rejected");
        check(!pool.validateDirtyRectUpdate(t1, 80, 90, 20, 10, fullStride, subRem - 1),
            "short buffer for dirtyRect rejected");

        /* Exhaust all 64 slots */
        pool.releaseAll();
        check(pool.getAllocatedCount() == 0 && pool.getTotalVramBytes() == 0L, "releaseAll zeroes pool");
        for (int i = 1; i <= DesktopSpiVersion.MAX_OVERLAY_TEXTURES; i++) {
            int id = pool.allocateOrReplace(0, 4, 4, 16, 64);
            check(id == i, "sequential slot " + i);
        }
        check(pool.allocateOrReplace(0, 4, 4, 16, 64) == 0, "65th slot rejected");
        check(pool.release(10), "release slot 10");
        check(!pool.release(10), "double release returns false");
        check(pool.allocateOrReplace(0, 4, 4, 16, 64) == 10, "reuses freed slot 10");
    }

    private static void testGuardedSessionFaultIsolationAndQuotas() {
        AtomicLong fakeClock = new AtomicLong(1_000L);
        AtomicInteger exitCalls = new AtomicInteger();
        AtomicInteger lastExitReason = new AtomicInteger();
        AtomicInteger destroyCalls = new AtomicInteger();
        AtomicInteger faultCalls = new AtomicInteger();
        boolean[] lastFaultFatal = new boolean[1];
        List<String> logged = new ArrayList<>();

        DesktopHost stubHost = new DesktopHost() {
            @Override public void configureWindow(int winId, int logicalW, int logicalH, int scale120, int stateFlags) {}
            @Override public void setWindowFocus(int winId, boolean focused) {}
            @Override public void requestCloseWindow(int winId) {}
            @Override public boolean dismissPopups(int winId) { return false; }
            @Override public void routePointer(int winId, int popupId, int kind, int timeMs, float localX, float localY, int arg) {}
            @Override public void routePointerRelative(int winId, float dx, float dy, long timeUs) {}
            @Override public void routePointerGesture(int winId, int popupId, int kind, int phase, int timeMs, int fingers,
                                                      float localX, float localY, float dx, float dy, float scale, float rotation) {}
            @Override public void unlockPointer(int winId) {}
            @Override public void routeTouch(int winId, int popupId, int kind, int timeMs, int pointerId, float localX, float localY) {}
            @Override public void routeStylus(int winId, int popupId, int kind, int toolKind, int timeMs,
                                              float localX, float localY, float pressure, float distance,
                                              float tiltXDeg, float tiltYDeg, int buttons) {}
            @Override public void routeKey(int winId, int timeMs, int evdevKey, int state, int modsDepressed, int modsLocked) {}
            @Override public void setVirtualModifiers(int winId, int virtMask) {}
            @Override public void setImeTargetWindow(int winId) {}
            @Override public void requestShowIme(int winId) {}
            @Override public void requestHideIme() {}
            @Override public int uploadOverlayTexture(int texId, int width, int height, ByteBuffer rgbaPremul, int strideBytes) {
                return texId;
            }
            @Override public boolean updateOverlayTextureRect(int texId, int dirtyX, int dirtyY, int dirtyW, int dirtyH,
                                                              ByteBuffer rgbaPremul, int strideBytes) {
                return true;
            }
            @Override public void releaseOverlayTexture(int texId) {}
            @Override public void openAppLauncher() {}
            @Override public void requestFrame() {}
            @Override public void log(int level, String tag, String message) { logged.add(message); }
            @Override public void requestExitDesktop(int reason, String detail) {
                exitCalls.incrementAndGet();
                lastExitReason.set(reason);
            }
        };

        /* 1. GuardedHost sessionGen fencing + overlay quota + log throttling */
        boolean[] genActive = new boolean[] { true };
        OverlayTexturePool pool = new OverlayTexturePool();
        GuardedDesktopSession.GuardedHost guardedHost = new GuardedDesktopSession.GuardedHost(
            stubHost, 7L, g -> genActive[0] && g == 7L, pool, fakeClock::get);

        ByteBuffer buf = ByteBuffer.allocateDirect(64);
        int assigned = guardedHost.uploadOverlayTexture(0, 4, 4, buf, 16);
        check(assigned == 1 && pool.isAllocated(1), "GuardedHost allocates overlay texId=1");
        check(guardedHost.updateOverlayTextureRect(1, 0, 0, 4, 4, buf, 16), "GuardedHost dirty rect ok");
        check(!guardedHost.updateOverlayTextureRect(1, 2, 2, 4, 4, buf, 16), "GuardedHost rejects OOB dirty rect");

        for (int i = 0; i < 20; i++) {
            guardedHost.log(DesktopHost.LOG_INFO, "T", "msg-" + i);
        }
        check(logged.size() == GuardedDesktopSession.LOG_THROTTLE_BURST,
            "GuardedHost log throttled at burst=" + GuardedDesktopSession.LOG_THROTTLE_BURST);
        fakeClock.addAndGet(GuardedDesktopSession.LOG_THROTTLE_WINDOW_MS + 1L);
        guardedHost.log(DesktopHost.LOG_INFO, "T", "after-window");
        check(logged.size() == GuardedDesktopSession.LOG_THROTTLE_BURST + 1, "log resumes after window");

        genActive[0] = false;
        check(guardedHost.uploadOverlayTexture(0, 4, 4, buf, 16) == 0, "stale gen blocks upload");
        guardedHost.requestExitDesktop(DesktopHost.EXIT_USER_REQUEST, "stale");
        check(exitCalls.get() == 0, "stale gen blocks requestExitDesktop");

        /* 2. RuntimeException isolation + onFrame validation + fallback */
        genActive[0] = true;
        AtomicInteger keyCalls = new AtomicInteger();
        DesktopSession buggySession = new DesktopSession() {
            @Override public void onDisplayChanged(DesktopHostInfo info) {}
            @Override public void onInsetsChanged(int l, int t, int r, int b, int imeB, boolean imeV) {}
            @Override public void onWindowOpened(DesktopWindowMeta meta) {}
            @Override public void onWindowMetaChanged(DesktopWindowMeta meta) {}
            @Override public void onWindowClientSizeChanged(int winId, int clientW, int clientH) {}
            @Override public void onWindowClosed(int winId) {}
            @Override public void onFrame(long nowNs, DesktopFrameOut out) {
                out.pushSolidRect(100, 0, 0xFF000000, 0, 0f, 0f, 0f, 500f, 500f, 0f, 0f, 0f, 0f, 0f, 1f);
                out.pushWindow(0, 200, 0, 0f, 0f, 100f, 100f, 0f, 0f, 0f, 0f, 0f, 1f, 0, 0f); /* invalid winId=0 */
            }
            @Override public boolean onTouchEvent(int a, int ai, int pc, int[] ids, float[] xs, float[] ys, long t) {
                return false;
            }
            @Override public boolean onPointerEvent(int k, long t, float x, float y, float dx, float dy, int b, int bs, int m) {
                return false;
            }
            @Override public boolean onKeyEvent(int a, int ev, int mods, int lmods, int rep, long t, boolean fb, boolean sr) {
                keyCalls.incrementAndGet();
                throw new IllegalStateException("boom in key");
            }
            @Override public void onDestroy() {
                destroyCalls.incrementAndGet();
                throw new RuntimeException("boom in destroy");
            }
        };

        GuardedDesktopSession guarded = new GuardedDesktopSession(
            buggySession, guardedHost, 7L, pool,
            (gen, method, err, fatal, summary) -> {
                faultCalls.incrementAndGet();
                lastFaultFatal[0] = fatal;
            },
            fakeClock::get);

        DesktopFrameOut frameOut = new DesktopFrameOut();
        guarded.onFrame(1000L, frameOut);
        check(!guarded.isTripped() && guarded.hasFirstFrameCompleted(), "valid onFrame completes");
        check(guarded.getFrameNormalizer().activeLayerCount() == 1
            && guarded.getFrameNormalizer().droppedLayerCount() == 1,
            "onFrame normalizer dropped invalid layer");

        boolean keyRes = guarded.onKeyEvent(DesktopSession.KEY_DOWN, 15, DesktopSpiVersion.MOD_ALT, 0, 0, 1L, true, false);
        check(!keyRes, "throwing onKeyEvent safely returns false");
        check(guarded.isTripped() && guarded.isDestroyed(), "session marked tripped & destroyed");
        check(faultCalls.get() == 1 && !lastFaultFatal[0], "FaultListener called with fatal=false");
        check(destroyCalls.get() == 1, "delegate.onDestroy called once despite throwing");
        check(exitCalls.get() == 1 && lastExitReason.get() == DesktopHost.EXIT_FALLBACK_ROOTLESS,
            "requestExitDesktop(EXIT_FALLBACK_ROOTLESS) called once");

        /* Subsequent calls after trip do not re-invoke delegate */
        guarded.onKeyEvent(DesktopSession.KEY_UP, 15, 0, 0, 0, 2L, true, false);
        check(keyCalls.get() == 1, "tripped session stops calling delegate");
        guarded.onFrame(2000L, frameOut);
        check(frameOut.skipComposite && frameOut.layerCount == 0, "tripped onFrame sets skipComposite");

        /* 3. Fatal LinkageError isolation */
        exitCalls.set(0);
        faultCalls.set(0);
        DesktopSession linkageBug = new DesktopSession() {
            @Override public void onDisplayChanged(DesktopHostInfo info) {}
            @Override public void onInsetsChanged(int l, int t, int r, int b, int imeB, boolean imeV) {}
            @Override public void onWindowOpened(DesktopWindowMeta meta) {}
            @Override public void onWindowMetaChanged(DesktopWindowMeta meta) {}
            @Override public void onWindowClientSizeChanged(int winId, int clientW, int clientH) {}
            @Override public void onWindowClosed(int winId) {}
            @Override public void onFrame(long nowNs, DesktopFrameOut out) {
                throw new NoSuchMethodError("ABI mismatch");
            }
            @Override public boolean onTouchEvent(int a, int ai, int pc, int[] ids, float[] xs, float[] ys, long t) {
                return false;
            }
            @Override public boolean onPointerEvent(int k, long t, float x, float y, float dx, float dy, int b, int bs, int m) {
                return false;
            }
            @Override public boolean onKeyEvent(int a, int ev, int mods, int lmods, int rep, long t, boolean fb, boolean sr) {
                return false;
            }
            @Override public void onDestroy() {}
        };
        GuardedDesktopSession guardedErr = new GuardedDesktopSession(
            linkageBug, guardedHost, 7L, pool,
            (gen, method, err, fatal, summary) -> {
                faultCalls.incrementAndGet();
                lastFaultFatal[0] = fatal;
            },
            fakeClock::get);
        guardedErr.onFrame(3000L, frameOut);
        check(guardedErr.isTripped(), "LinkageError caught and tripped");
        check(frameOut.skipComposite && frameOut.layerCount == 0, "faulted onFrame resets output");
        check(faultCalls.get() == 1 && lastFaultFatal[0], "LinkageError reported as fatal=true");
        check(exitCalls.get() == 1 && lastExitReason.get() == DesktopHost.EXIT_FALLBACK_ROOTLESS,
            "LinkageError triggers Rootless fallback");
    }

    public static void main(String[] args) {
        testFrameMonotonicZeroCopyAndStableSort();
        testFrameValidationQuotasAndSanitization();
        testOverlayTexturePoolQuotasAndBounds();
        testGuardedSessionFaultIsolationAndQuotas();
        System.out.println("DesktopSpiLogicTest: " + passed + " checks passed");
    }
}
