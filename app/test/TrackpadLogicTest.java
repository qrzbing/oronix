package today.honkai.oronix;

import java.util.ArrayList;
import java.util.List;

public final class TrackpadLogicTest {
    private static final float TEST_DPI = 254.0f; /* Exact 10 px/mm for crisp deterministic geometry */
    private static final float PX_PER_MM = TEST_DPI / 25.4f;
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    private static void checkNear(float actual, float expected, float eps, String msg) {
        if (!Float.isFinite(actual) || Math.abs(actual - expected) > eps) {
            throw new AssertionError("FAIL: " + msg + " (expected=" + expected + ", actual=" + actual + ")");
        }
        passed++;
    }

    private static float mm(float v) { return v * PX_PER_MM; }

    private static final class RecordingSink implements TrackpadLogic.Sink {
        final List<String> events = new ArrayList<>();
        final List<float[]> moves = new ArrayList<>();
        final List<float[]> scrolls = new ArrayList<>();
        final List<float[]> pinches = new ArrayList<>();
        int actionStarts = 0;
        int actionEnds = 0;
        int mmbStarts = 0;
        int mmbEnds = 0;
        int singleTapCompletions = 0;
        float sumMoveX = 0f, sumMoveY = 0f;
        float sumScrollV = 0f, sumScrollH = 0f;
        int lastScrollStopMask = 0;
        int scrollStopCount = 0;
        int pinchBeginCount = 0;
        int pinchEndCount = 0;
        boolean lastPinchCancelled = false;
        boolean lastActionCancelled = false;

        void clear() {
            events.clear();
            moves.clear();
            scrolls.clear();
            pinches.clear();
            actionStarts = 0;
            actionEnds = 0;
            mmbStarts = 0;
            mmbEnds = 0;
            singleTapCompletions = 0;
            sumMoveX = 0f;
            sumMoveY = 0f;
            sumScrollV = 0f;
            sumScrollH = 0f;
            lastScrollStopMask = 0;
            scrollStopCount = 0;
            pinchBeginCount = 0;
            pinchEndCount = 0;
            lastPinchCancelled = false;
            lastActionCancelled = false;
        }

        int countEventsPrefix(String prefix) {
            int c = 0;
            for (String e : events) {
                if (e.startsWith(prefix)) c++;
            }
            return c;
        }

        @Override
        public void onActionStarted(boolean isMmb) {
            actionStarts++;
            if (isMmb) mmbStarts++;
            events.add("ACT_START:" + (isMmb ? "MMB" : "STD"));
        }

        @Override
        public void onActionEnded(boolean isMmb, boolean cancelled) {
            actionEnds++;
            if (isMmb) mmbEnds++;
            lastActionCancelled = cancelled;
            events.add("ACT_END:" + (isMmb ? "MMB" : "STD") + (cancelled ? ":CANCEL" : ":OK"));
        }

        @Override
        public void onMoveDelta(float dxLog, float dyLog, long timeMs) {
            check(Float.isFinite(dxLog) && Float.isFinite(dyLog), "move delta finite");
            moves.add(new float[] { dxLog, dyLog });
            sumMoveX += dxLog;
            sumMoveY += dyLog;
            events.add("MOVE");
        }

        @Override
        public void onButton(int button, boolean pressed, long timeMs) {
            String name = button == TrackpadLogic.BTN_LEFT ? "L"
                : (button == TrackpadLogic.BTN_RIGHT ? "R"
                    : (button == TrackpadLogic.BTN_MIDDLE ? "M" : Integer.toHexString(button)));
            events.add("BTN:" + name + ":" + (pressed ? "DOWN" : "UP"));
        }

        @Override
        public void onSingleLeftTapCompleted(long timeMs) {
            singleTapCompletions++;
            events.add("SINGLE_TAP");
        }

        @Override
        public void onScroll(float vDeltaLog, float hDeltaLog, long timeMs) {
            check(Float.isFinite(vDeltaLog) && Float.isFinite(hDeltaLog), "scroll delta finite");
            scrolls.add(new float[] { vDeltaLog, hDeltaLog });
            sumScrollV += vDeltaLog;
            sumScrollH += hDeltaLog;
            events.add("SCROLL");
        }

        @Override
        public void onScrollStop(int axesMask, long timeMs) {
            scrollStopCount++;
            lastScrollStopMask = axesMask;
            events.add("SCROLL_STOP:" + axesMask);
        }

        @Override
        public void onPinchBegin(long timeMs) {
            pinchBeginCount++;
            events.add("PINCH_BEGIN");
        }

        @Override
        public void onPinchUpdate(float dxLog, float dyLog, float scale, float rotationDeg, long timeMs) {
            check(Float.isFinite(dxLog) && Float.isFinite(dyLog)
                && Float.isFinite(scale) && Float.isFinite(rotationDeg), "pinch update finite");
            pinches.add(new float[] { dxLog, dyLog, scale, rotationDeg });
            events.add("PINCH_UPDATE");
        }

        @Override
        public void onPinchEnd(boolean cancelled, long timeMs) {
            pinchEndCount++;
            lastPinchCancelled = cancelled;
            events.add("PINCH_END:" + (cancelled ? "CANCEL" : "OK"));
        }
    }

    private static TrackpadLogic makeLogic(TrackpadLogic.Sink sink) {
        TrackpadLogic tp = new TrackpadLogic(sink);
        tp.setDisplayMetrics(TEST_DPI, TEST_DPI, 2.0f);
        return tp;
    }

    /* Suite 1: DPI normalization, pointer/scroll acceleration curves, and EMA velocity */
    private static void testDpiNormalizationAndAccelCurve() {
        checkNear(TrackpadLogic.sanitizeDpi(440f, 3.0f), 440f, 1e-4f, "valid DPI kept");
        checkNear(TrackpadLogic.sanitizeDpi(72f, 2.0f), 72f, 1e-4f, "min DPI boundary 72");
        checkNear(TrackpadLogic.sanitizeDpi(1200f, 2.0f), 1200f, 1e-4f, "max DPI boundary 1200");
        checkNear(TrackpadLogic.sanitizeDpi(0f, 2.5f), 400f, 1e-4f, "0 DPI falls back to density*160");
        checkNear(TrackpadLogic.sanitizeDpi(50f, 2.0f), 320f, 1e-4f, "low DPI < 72 falls back to density*160");
        checkNear(TrackpadLogic.sanitizeDpi(2500f, 3.0f), 480f, 1e-4f, "high DPI > 1200 falls back to density*160");
        checkNear(TrackpadLogic.sanitizeDpi(Float.NaN, 0f), 320f, 1e-4f, "NaN DPI + 0 density falls back to 320");
        checkNear(TrackpadLogic.sanitizeDpi(-100f, Float.POSITIVE_INFINITY), 320f, 1e-4f, "invalid density falls back to 320");
        checkNear(TrackpadLogic.sanitizeDpi(0f, 0.1f), 320f, 1e-4f, "density*160 < 72 falls back to 320");

        RecordingSink sink = new RecordingSink();
        TrackpadLogic tp = new TrackpadLogic(sink);
        tp.setDisplayMetrics(254f, 508f, 2.0f);
        checkNear(tp.getMmPerPxX(), 0.1f, 1e-5f, "mmPerPxX for 254 dpi");
        checkNear(tp.getMmPerPxY(), 0.05f, 1e-5f, "mmPerPxY for 508 dpi");

        /* 3-zone C0 monotonic pointer acceleration curve */
        checkNear(TrackpadLogic.pointerGainLogPxPerMm(0f), 3.5f, 1e-5f, "gain(0) == 3.5");
        checkNear(TrackpadLogic.pointerGainLogPxPerMm(-10f), 3.5f, 1e-5f, "gain(-10) == 3.5");
        checkNear(TrackpadLogic.pointerGainLogPxPerMm(Float.NaN), 3.5f, 1e-5f, "gain(NaN) == 3.5");
        checkNear(TrackpadLogic.pointerGainLogPxPerMm(12.5f), 5.75f, 1e-4f, "gain(12.5) linear midpoint == 5.75");
        checkNear(TrackpadLogic.pointerGainLogPxPerMm(25.0f), 8.0f, 1e-5f, "gain(25) == 8.0");
        checkNear(TrackpadLogic.pointerGainLogPxPerMm(172.5f), 23.0f, 1e-4f, "gain(172.5) smooth Hermite-linear midpoint == 23.0");
        checkNear(TrackpadLogic.pointerGainLogPxPerMm(320.0f), 38.0f, 1e-5f, "gain(320) == 38.0");
        checkNear(TrackpadLogic.pointerGainLogPxPerMm(900.0f), 38.0f, 1e-5f, "gain(900) capped at 38.0");
        checkNear(TrackpadLogic.pointerGainLogPxPerMm(Float.POSITIVE_INFINITY), 38.0f, 1e-5f, "gain(+Inf) capped at 38.0");

        /* Verify strict monotonicity and C0 continuity across [0, 400] */
        float prevG = TrackpadLogic.pointerGainLogPxPerMm(0f);
        for (int v = 1; v <= 400; v++) {
            float g = TrackpadLogic.pointerGainLogPxPerMm((float) v);
            check(g >= prevG - 1e-6f, "pointerGain monotonic at v=" + v);
            if (v <= 320) check(g > prevG, "pointerGain strictly increasing at v=" + v);
            prevG = g;
        }
        check(Math.abs(TrackpadLogic.pointerGainLogPxPerMm(25.001f) - 8.0f) < 0.01f, "C0 continuity at v=25");
        check(Math.abs(TrackpadLogic.pointerGainLogPxPerMm(319.999f) - 38.0f) < 0.01f, "C0 continuity at v=320");

        /* EMA velocity pause reset (>80ms) and dt<=0 guard */
        TrackpadLogic velTp = makeLogic(sink);
        velTp.onFingerDown(0, 0f, 0f, 1000L);
        /* Move past dead-zone at high speed: 5mm in 10ms = 500 mm/s */
        velTp.onFingerMotion(0, mm(5.0f), 0f, 1010L);
        velTp.onFrame(1010L);
        float highV = velTp.getEmaVelocityMmPerSec();
        check(highV > 150f && Float.isFinite(highV), "EMA rises rapidly on fast swipe");
        /* Duplicate / backwards timestamp dt <= 0 must not produce NaN/Inf or drop speed */
        velTp.onFingerMotion(0, mm(6.0f), 0f, 1010L);
        velTp.onFrame(1010L);
        velTp.onFingerMotion(0, mm(7.0f), 0f, 1005L);
        velTp.onFrame(1005L);
        check(Float.isFinite(velTp.getEmaVelocityMmPerSec()) && velTp.getEmaVelocityMmPerSec() == highV,
            "dt<=0 preserves finite EMA safely");
        /* Pause > 80ms resets EMA to 0 */
        velTp.onFingerMotion(0, mm(7.5f), 0f, 1120L);
        velTp.onFrame(1120L);
        checkNear(velTp.getEmaVelocityMmPerSec(), 0f, 1e-5f, "dt > 80ms pause resets EMA to 0");
        velTp.onFingerUp(0, 1130L);

        /* Sensitivity clamping */
        velTp.setSensitivity(0.1f);
        checkNear(velTp.getSensitivity(), 0.5f, 1e-5f, "sensitivity clamped min 0.5");
        velTp.setSensitivity(9.0f);
        checkNear(velTp.getSensitivity(), 2.5f, 1e-5f, "sensitivity clamped max 2.5");
        velTp.setSensitivity(Float.NaN);
        checkNear(velTp.getSensitivity(), 1.0f, 1e-5f, "NaN sensitivity defaults to 1.0");
    }

    /* Suite 2: Dead-zone smooth excess breakout & 0.25 logPx sub-pixel remainder retention */
    private static void testDeadZoneAndSubPixelRetention() {
        RecordingSink sink = new RecordingSink();
        TrackpadLogic tp = makeLogic(sink);

        /* Stay inside 1.6mm dead-zone -> zero moves */
        tp.onFingerDown(0, 0f, 0f, 100L);
        tp.onFingerMotion(0, mm(0.8f), 0f, 116L);
        tp.onFrame(116L);
        tp.onFingerMotion(0, mm(1.55f), 0f, 132L);
        tp.onFrame(132L);
        check(tp.getState() == TrackpadLogic.STATE_1F_PENDING, "inside 1.6mm remains 1F_PENDING");
        check(sink.moves.isEmpty(), "inside dead-zone emits zero moves");

        /* Slow nudge just across 1.6mm -> smooth tiny excess vector (no cursor jump) */
        tp.onFingerMotion(0, mm(1.70f), 0f, 250L); /* pause > 80ms resets vel to 0 -> gain 3.5 */
        tp.onFrame(250L);
        check(tp.getState() == TrackpadLogic.STATE_1F_MOVE, "crossing 1.6mm enters 1F_MOVE");
        /* Excess = 0.10mm * 3.5 = 0.35 logPx -> quantized to 0.25 logPx, remainder 0.10 */
        checkNear(sink.sumMoveX, 0.25f, 1e-4f, "slow breakout emits 0.25 logPx without jump");
        checkNear(tp.getPtrRemX(), 0.10f, 1e-3f, "sub-pixel remainder 0.10 retained");

        /* Tiny micro-moves accumulate across 0.25 quantum without loss */
        sink.clear();
        long t = 400L; /* pause resets vel to 0 on each >80ms step so gain stays exact 3.5 */
        float curMm = 1.70f;
        /* Start with rem 0.10; add 10 steps of 0.05mm each (= 0.175 logPx/step -> 1.75 logPx + 0.10 = 1.85 -> 1.75 emitted, rem 0.10) */
        for (int i = 0; i < 10; i++) {
            curMm += 0.05f;
            t += 100L;
            tp.onFingerMotion(0, mm(curMm), 0f, t);
            tp.onFrame(t);
        }
        checkNear(sink.sumMoveX, 1.75f, 1e-3f, "10 sub-quantum steps accumulate cleanly to 1.75 logPx");
        checkNear(tp.getPtrRemX(), 0.10f, 1e-2f, "remainder preserved after accumulation");
        for (float[] mv : sink.moves) {
            checkNear(Math.round(mv[0] * 4f) * 0.25f, mv[0], 1e-5f, "every move is exact 0.25 logPx multiple");
        }

        /* Gesture end resets remainders */
        tp.onFingerUp(0, t + 10L);
        check(tp.getState() == TrackpadLogic.STATE_IDLE, "lift returns to IDLE");
        checkNear(tp.getPtrRemX(), 0f, 1e-6f, "ptrRemX reset on lift");
        checkNear(tp.getPtrRemY(), 0f, 1e-6f, "ptrRemY reset on lift");

        /* Fast flick breakout: 0 -> 15mm in 16ms -> large excess (13.4mm) at high gain, zero lost swipe */
        sink.clear();
        tp.onFingerDown(0, 0f, 0f, 2000L);
        tp.onFingerMotion(0, mm(15.0f), 0f, 2016L);
        tp.onFrame(2016L);
        check(tp.getState() == TrackpadLogic.STATE_1F_MOVE, "fast flick enters 1F_MOVE");
        check(sink.sumMoveX > 250f, "fast flick excess vector moves rapidly (sumMoveX=" + sink.sumMoveX + ")");
        tp.onFingerUp(0, 2032L);
    }

    /* Suite 3: Hover preserves one-shot mods & single tap */
    private static void testHoverAndSingleTap() {
        RecordingSink sink = new RecordingSink();
        TrackpadLogic tp = makeLogic(sink);

        /* 1F hover never calls onActionStarted/onActionEnded */
        tp.onFingerDown(0, 0f, 0f, 100L);
        tp.onFingerMotion(0, mm(10.0f), mm(5.0f), 116L);
        tp.onFrame(116L);
        tp.onFingerUp(0, 140L);
        check(sink.actionStarts == 0 && sink.actionEnds == 0, "hover move fires zero action start/end");
        check(sink.countEventsPrefix("BTN:") == 0, "hover move emits zero buttons");
        check(sink.singleTapCompletions == 0, "hover move emits zero singleTapCompletions");

        /* Single tap emits BTN_LEFT down+up + onSingleLeftTapCompleted immediately on lift */
        sink.clear();
        tp.onFingerDown(0, mm(50f), mm(50f), 500L);
        tp.onFingerMotion(0, mm(50.5f), mm(50.2f), 530L);
        tp.onFrame(530L);
        tp.onFingerUp(0, 560L);
        check(sink.actionStarts == 1 && sink.actionEnds == 1 && sink.mmbStarts == 0, "single tap wraps in std action");
        check(sink.events.contains("BTN:L:DOWN") && sink.events.contains("BTN:L:UP"), "single tap emits BTN_LEFT down+up");
        check(sink.singleTapCompletions == 1, "single tap fires onSingleLeftTapCompleted");
        check(sink.moves.isEmpty(), "single tap within dead-zone emits zero moves");

        /* Long motionless hold > 280ms does not click */
        sink.clear();
        tp.onFingerDown(0, mm(50f), mm(50f), 1000L);
        tp.onFingerUp(0, 1350L);
        check(sink.countEventsPrefix("BTN:") == 0 && sink.actionStarts == 0, "long motionless hold emits no click");

        /* Tap-to-click OFF suppresses taps while move still works */
        sink.clear();
        tp.setTapClickEnabled(false);
        tp.onFingerDown(0, mm(10f), mm(10f), 2000L);
        tp.onFingerUp(0, 2040L);
        check(sink.countEventsPrefix("BTN:") == 0, "tapClick OFF suppresses 1F tap");
        tp.onFingerDown(0, mm(10f), mm(10f), 2100L);
        tp.onFingerMotion(0, mm(15f), mm(10f), 2116L);
        tp.onFrame(2116L);
        tp.onFingerUp(0, 2132L);
        check(sink.sumMoveX > 0f, "tapClick OFF still allows cursor move");
    }

    /* Suite 4: Deferred double-tap-and-drag & triple-click */
    private static void testDoubleTapDragAndTripleClick() {
        RecordingSink sink = new RecordingSink();
        TrackpadLogic tp = makeLogic(sink);

        /* Tap 1 -> down 2 within 280ms & 12mm -> deferred STATE_1F_DRAG_PENDING (NO premature BTN_LEFT!) */
        tp.onFingerDown(0, mm(20f), mm(20f), 100L);
        tp.onFingerUp(0, 140L);
        sink.clear();

        tp.onFingerDown(0, mm(22f), mm(20f), 260L);
        check(tp.getState() == TrackpadLogic.STATE_1F_DRAG_PENDING, "down 2 enters STATE_1F_DRAG_PENDING");
        check(sink.countEventsPrefix("BTN:") == 0 && sink.actionStarts == 0, "BTN_LEFT is deferred in DRAG_PENDING");

        /* Move < 1.2mm still deferred */
        tp.onFingerMotion(0, mm(22.9f), mm(20f), 276L);
        tp.onFrame(276L);
        check(tp.getState() == TrackpadLogic.STATE_1F_DRAG_PENDING, "below 1.2mm stays DRAG_PENDING");
        check(sink.countEventsPrefix("BTN:") == 0, "no BTN_LEFT below 1.2mm slop");

        /* Move >= 1.2mm -> commits STATE_1F_DRAG with BTN_LEFT down + drag move */
        tp.onFingerMotion(0, mm(24.0f), mm(20f), 292L);
        tp.onFrame(292L);
        check(tp.getState() == TrackpadLogic.STATE_1F_DRAG, "crossing 1.2mm enters STATE_1F_DRAG");
        check(sink.actionStarts == 1 && sink.events.contains("BTN:L:DOWN") && !sink.events.contains("BTN:L:UP"),
            "BTN_LEFT held during drag");
        check(sink.sumMoveX > 0f, "drag emits pointer motion");

        /* Secondary resting finger during drag ignored; primary lift IMMEDIATELY releases BTN_LEFT -> DRAIN */
        tp.onFingerDown(1, mm(60f), mm(60f), 310L);
        check(tp.getState() == TrackpadLogic.STATE_1F_DRAG, "2nd finger ignored during 1F drag");
        tp.onFingerUp(0, 340L);
        check(sink.events.contains("BTN:L:UP") && sink.actionEnds == 1, "primary lift immediately releases BTN_LEFT");
        check(tp.getState() == TrackpadLogic.STATE_DRAIN, "remaining 2nd finger enters STATE_DRAIN");
        tp.onFingerUp(1, 360L);
        check(tp.getState() == TrackpadLogic.STATE_IDLE, "drain exits to IDLE on last lift");

        /* Triple-click: 3 rapid taps -> 3 clean BTN_LEFT down+up pairs */
        sink.clear();
        tp.onFingerDown(0, mm(30f), mm(30f), 1000L);
        tp.onFingerUp(0, 1030L);
        tp.onFingerDown(0, mm(31f), mm(30f), 1120L);
        check(tp.getState() == TrackpadLogic.STATE_1F_DRAG_PENDING, "tap 2 down enters DRAG_PENDING");
        tp.onFingerUp(0, 1150L);
        tp.onFingerDown(0, mm(30.5f), mm(30.5f), 1240L);
        check(tp.getState() == TrackpadLogic.STATE_1F_DRAG_PENDING, "tap 3 down enters DRAG_PENDING");
        tp.onFingerUp(0, 1270L);
        check(sink.countEventsPrefix("BTN:L:DOWN") == 3 && sink.countEventsPrefix("BTN:L:UP") == 3,
            "triple-click emits exactly 3 BTN_LEFT pairs");

        /* Down 2 outside 280ms or > 12mm does NOT enter DRAG_PENDING */
        tp.onFingerDown(0, mm(30f), mm(30f), 2000L);
        tp.onFingerUp(0, 2030L);
        tp.onFingerDown(0, mm(45f), mm(30f), 2100L); /* 15mm > 12mm */
        check(tp.getState() == TrackpadLogic.STATE_1F_PENDING, ">12mm skips DRAG_PENDING");
        tp.onFingerUp(0, 2130L);

        tp.onFingerDown(0, mm(45f), mm(30f), 2500L); /* 370ms > 280ms */
        check(tp.getState() == TrackpadLogic.STATE_1F_PENDING, ">280ms skips DRAG_PENDING");
        tp.onFingerUp(0, 2530L);
    }

    /* Suite 5: Staggered 2F right-click (including immediately after 1F tap with zero stray BTN_LEFT) */
    private static void testStaggeredTwoFingerRightClick() {
        RecordingSink sink = new RecordingSink();
        TrackpadLogic tp = makeLogic(sink);

        /* Standard staggered 2F tap */
        tp.onFingerDown(0, mm(20f), mm(20f), 100L);
        tp.onFingerDown(1, mm(35f), mm(20f), 115L);
        check(tp.getState() == TrackpadLogic.STATE_2F_PENDING, "2nd finger enters 2F_PENDING");
        tp.onFingerUp(0, 155L);
        check(tp.getState() == TrackpadLogic.STATE_2F_PENDING_RELEASE, "1st lift enters 2F_PENDING_RELEASE");
        check(sink.countEventsPrefix("BTN:") == 0, "no click until both fingers lift");
        tp.onFingerUp(1, 175L);
        check(tp.getState() == TrackpadLogic.STATE_IDLE, "2nd lift returns to IDLE");
        check(sink.countEventsPrefix("BTN:R:DOWN") == 1 && sink.countEventsPrefix("BTN:R:UP") == 1,
            "staggered 2F tap emits BTN_RIGHT");
        check(sink.countEventsPrefix("BTN:L:") == 0, "no stray BTN_LEFT");

        /* CRITICAL: Staggered 2F tap IMMEDIATELY after a 1F tap (finger 0 lands in STATE_1F_DRAG_PENDING) */
        sink.clear();
        tp.onFingerDown(0, mm(20f), mm(20f), 1000L);
        tp.onFingerUp(0, 1030L);
        check(sink.countEventsPrefix("BTN:L:DOWN") == 1 && sink.countEventsPrefix("BTN:L:UP") == 1, "initial 1F tap");
        sink.clear();

        /* 80ms later (inside 280ms double-tap window & 0mm away!), user does a staggered 2F right-click */
        tp.onFingerDown(0, mm(20f), mm(20f), 1110L);
        check(tp.getState() == TrackpadLogic.STATE_1F_DRAG_PENDING, "finger 0 enters deferred DRAG_PENDING");
        tp.onFingerDown(1, mm(35f), mm(20f), 1125L);
        check(tp.getState() == TrackpadLogic.STATE_2F_PENDING, "finger 1 transitions DRAG_PENDING -> 2F_PENDING");
        tp.onFingerUp(0, 1165L);
        tp.onFingerUp(1, 1180L);
        check(sink.countEventsPrefix("BTN:L:") == 0, "staggered 2F tap after 1F tap emits ZERO stray BTN_LEFT");
        check(sink.countEventsPrefix("BTN:R:DOWN") == 1 && sink.countEventsPrefix("BTN:R:UP") == 1,
            "staggered 2F tap after 1F tap emits clean BTN_RIGHT");

        /* 2F tap exceeding 280ms emits no right click */
        sink.clear();
        tp.onFingerDown(0, mm(20f), mm(20f), 2000L);
        tp.onFingerDown(1, mm(35f), mm(20f), 2015L);
        tp.onFingerUp(0, 2290L);
        tp.onFingerUp(1, 2310L);
        check(sink.countEventsPrefix("BTN:") == 0, ">280ms 2F tap emits no click");

        /* Remaining finger moving > 2.5mm during 2F_PENDING_RELEASE drains cleanly */
        sink.clear();
        tp.onFingerDown(0, mm(20f), mm(20f), 3000L);
        tp.onFingerDown(1, mm(35f), mm(20f), 3010L);
        tp.onFingerUp(0, 3040L);
        tp.onFingerMotion(1, mm(38.5f), mm(20f), 3055L);
        tp.onFrame(3055L);
        check(tp.getState() == TrackpadLogic.STATE_DRAIN, "excess drift in 2F_PENDING_RELEASE drains");
        tp.onFingerUp(1, 3070L);
        check(sink.countEventsPrefix("BTN:") == 0 && sink.moves.isEmpty(), "drained 2F release emits nothing");
    }

    /* Suite 6: 2F scroll natural/traditional, cross-axis noise gate, speed ramp, and drain */
    private static void testTwoFingerScrollNaturalTraditionalAndDrain() {
        RecordingSink sink = new RecordingSink();
        TrackpadLogic tp = makeLogic(sink);
        tp.setNaturalScroll(true);

        /* Natural scroll: fingers moving UP (dy < 0) with tiny 10% horizontal noise -> positive vDelta, zero hDelta */
        tp.onFingerDown(0, mm(20f), mm(50f), 100L);
        tp.onFingerDown(1, mm(35f), mm(50f), 105L);
        tp.onFingerMotion(0, mm(20.4f), mm(46.0f), 125L);
        tp.onFingerMotion(1, mm(35.4f), mm(46.0f), 125L);
        tp.onFrame(125L);
        check(tp.getState() == TrackpadLogic.STATE_2F_SCROLL, "2F >= 2.2mm commits STATE_2F_SCROLL");
        check(sink.actionStarts == 1 && sink.sumScrollV > 0f, "natural scroll UP emits +vDeltaLog");
        checkNear(sink.sumScrollH, 0f, 1e-5f, "soft cross-axis noise gate suppresses <25% horizontal drift");

        /* Diagonal scroll (dx == dy) emits BOTH axes */
        tp.onFingerMotion(0, mm(17.4f), mm(43.0f), 145L);
        tp.onFingerMotion(1, mm(32.4f), mm(43.0f), 145L);
        tp.onFrame(145L);
        check(sink.sumScrollH > 0f, "diagonal 2F scroll passes horizontal axis freely");

        /* Lifting 1 finger emits AXIS_STOP(3) and drains remaining finger */
        tp.onFingerUp(0, 165L);
        check(sink.scrollStopCount == 1 && sink.lastScrollStopMask == 3, "lift emits AXIS_STOP for both axes");
        check(sink.actionEnds == 1, "scroll end closes action");
        check(tp.getState() == TrackpadLogic.STATE_DRAIN, "remaining finger after scroll enters STATE_DRAIN");
        sink.clear();
        tp.onFingerMotion(1, mm(50f), mm(50f), 185L);
        tp.onFrame(185L);
        tp.onFingerUp(1, 200L);
        check(sink.events.isEmpty() && tp.getState() == TrackpadLogic.STATE_IDLE,
            "drained finger after scroll emits zero moves/clicks");

        /* Traditional scroll: fingers moving UP (dy < 0) -> negative vDeltaLog */
        sink.clear();
        tp.setNaturalScroll(false);
        tp.onFingerDown(0, mm(20f), mm(50f), 500L);
        tp.onFingerDown(1, mm(35f), mm(50f), 505L);
        tp.onFingerMotion(0, mm(20f), mm(45f), 525L);
        tp.onFingerMotion(1, mm(35f), mm(45f), 525L);
        tp.onFrame(525L);
        check(sink.sumScrollV < 0f, "traditional scroll UP emits negative vDeltaLog");
        tp.onFingerUp(0, 540L);
        tp.onFingerUp(1, 550L);
        check(sink.scrollStopCount == 1 && sink.lastScrollStopMask == 1, "vertical-only scroll stops axis mask 1");
    }

    /* Suite 7: 2F scroll vs pinch disambiguation, rotation wrap, and hard-lock */
    private static void testTwoFingerPinchDisambiguationAndHardLock() {
        RecordingSink sink = new RecordingSink();
        TrackpadLogic tp = makeLogic(sink);
        tp.setPinchSupported(true);

        /* Pinch tested BEFORE scroll: Finger 0 stays at (0,0), Finger 1 moves from (20mm,0) to (26mm,0).
         * spanDelta = 6.0mm >= 3.2mm, centroidDelta = 3.0mm >= 2.2mm, 6.0 > 3.0 * 0.90 -> PINCH wins! */
        tp.onFingerDown(0, mm(0f), mm(0f), 100L);
        tp.onFingerDown(1, mm(20f), mm(0f), 105L);
        tp.onFingerMotion(1, mm(26f), mm(0f), 125L);
        tp.onFrame(125L);
        check(tp.getState() == TrackpadLogic.STATE_2F_PINCH, "pinch wins over scroll when spanDelta > 0.90*centroidDelta");
        check(sink.pinchBeginCount == 1 && sink.pinches.size() == 1 && sink.scrolls.isEmpty(),
            "pinch emits begin+update and zero scroll");
        checkNear(sink.pinches.get(0)[0], 3.0f * 6.0f, 0.05f, "pinch centroid pan uses 6.0 logPx/mm");
        checkNear(sink.pinches.get(0)[2], 26.0f / 20.0f, 1e-3f, "pinch scale == 1.3");

        /* Hard-lock in STATE_2F_PINCH: huge pure translation does NOT switch to scroll */
        tp.onFingerMotion(0, mm(20f), mm(10f), 145L);
        tp.onFingerMotion(1, mm(46f), mm(10f), 145L);
        tp.onFrame(145L);
        check(tp.getState() == TrackpadLogic.STATE_2F_PINCH && sink.scrolls.isEmpty(),
            "hard-locked in STATE_2F_PINCH");
        checkNear(sink.pinches.get(1)[0], 20.0f * 6.0f, 0.1f, "subsequent pinch pan dx == 120 logPx");
        checkNear(sink.pinches.get(1)[1], 10.0f * 6.0f, 0.1f, "subsequent pinch pan dy == 60 logPx");
        tp.onFingerUp(0, 165L);
        check(sink.pinchEndCount == 1 && !sink.lastPinchCancelled, "pinch ends cleanly on 1st finger lift");
        check(tp.getState() == TrackpadLogic.STATE_DRAIN, "remaining pinch finger drains");
        tp.onFingerUp(1, 180L);

        /* Rotation wrap across +/-180 deg discontinuity (+175 deg -> -175 deg => +10 deg) */
        sink.clear();
        float r = 20f;
        float a1 = (float) Math.toRadians(175.0);
        float a2 = (float) Math.toRadians(-175.0);
        tp.onFingerDown(0, 0f, 0f, 500L);
        tp.onFingerDown(1, mm((float) (r * Math.cos(a1))), mm((float) (r * Math.sin(a1))), 505L);
        /* Expand span to commit pinch at angle +175 deg */
        tp.onFingerMotion(1, mm((float) (25f * Math.cos(a1))), mm((float) (25f * Math.sin(a1))), 520L);
        tp.onFrame(520L);
        check(tp.getState() == TrackpadLogic.STATE_2F_PINCH, "entered pinch at +175 deg");
        /* Rotate across +/-180 deg to -175 deg */
        tp.onFingerMotion(1, mm((float) (25f * Math.cos(a2))), mm((float) (25f * Math.sin(a2))), 540L);
        tp.onFrame(540L);
        checkNear(sink.pinches.get(1)[3], 10.0f, 0.1f, "rotation wrapped across +/-180 deg (+10 deg, not -350)");
        tp.onFingerUp(0, 560L);
        tp.onFingerUp(1, 570L);

        /* Hard-lock in STATE_2F_SCROLL: once committed to scroll, expanding span never switches to pinch */
        sink.clear();
        tp.onFingerDown(0, mm(10f), mm(20f), 1000L);
        tp.onFingerDown(1, mm(25f), mm(20f), 1005L);
        tp.onFingerMotion(0, mm(10f), mm(24f), 1025L);
        tp.onFingerMotion(1, mm(25f), mm(24f), 1025L);
        tp.onFrame(1025L);
        check(tp.getState() == TrackpadLogic.STATE_2F_SCROLL, "parallel swipe commits STATE_2F_SCROLL");
        tp.onFingerMotion(0, mm(0f), mm(24f), 1045L);
        tp.onFingerMotion(1, mm(50f), mm(24f), 1045L);
        tp.onFrame(1045L);
        check(tp.getState() == TrackpadLogic.STATE_2F_SCROLL && sink.pinchBeginCount == 0,
            "hard-locked in STATE_2F_SCROLL despite huge span expansion");
        tp.onFingerUp(0, 1060L);
        tp.onFingerUp(1, 1070L);

        /* startSpanMm < 6.0mm or pinchSupported == false never enters pinch */
        sink.clear();
        tp.onFingerDown(0, mm(10f), mm(10f), 1500L);
        tp.onFingerDown(1, mm(14f), mm(10f), 1505L); /* 4mm < 6mm */
        tp.onFingerMotion(1, mm(22f), mm(10f), 1525L);
        tp.onFrame(1525L);
        check(sink.pinchBeginCount == 0 && tp.getState() == TrackpadLogic.STATE_2F_SCROLL,
            "startSpan < 6mm rejects pinch and falls back to scroll");
        tp.onFingerUp(0, 1540L);
        tp.onFingerUp(1, 1550L);

        sink.clear();
        tp.setPinchSupported(false);
        tp.onFingerDown(0, mm(0f), mm(0f), 2000L);
        tp.onFingerDown(1, mm(20f), mm(0f), 2005L);
        tp.onFingerMotion(1, mm(30f), mm(0f), 2025L);
        tp.onFrame(2025L);
        check(sink.pinchBeginCount == 0 && tp.getState() == TrackpadLogic.STATE_2F_SCROLL,
            "pinchSupported=false never enters pinch");
        tp.onFingerUp(0, 2040L);
        tp.onFingerUp(1, 2050L);
    }

    /* Suite 8: 3F tap & OEM-safe 3F swipe vs opt-in 3F MMB drag */
    private static void testThreeFingerTapSafeSwipeAndMmbDrag() {
        RecordingSink sink = new RecordingSink();
        TrackpadLogic tp = makeLogic(sink);
        tp.setThreeFingerMmbDrag(false);

        /* 3F tap emits BTN_MIDDLE safely even when 3F-drag is OFF */
        tp.onFingerDown(0, mm(10f), mm(20f), 100L);
        tp.onFingerDown(1, mm(20f), mm(20f), 110L);
        tp.onFingerDown(2, mm(30f), mm(20f), 120L);
        check(tp.getState() == TrackpadLogic.STATE_3F_PENDING, "3rd finger enters 3F_PENDING");
        tp.onFingerUp(0, 150L);
        check(tp.getState() == TrackpadLogic.STATE_3F_PENDING_RELEASE, "staggered 3F release");
        tp.onFingerUp(1, 165L);
        check(tp.getState() == TrackpadLogic.STATE_3F_PENDING_RELEASE, "still 3F_PENDING_RELEASE with 1 finger left");
        tp.onFingerUp(2, 180L);
        check(tp.getState() == TrackpadLogic.STATE_IDLE, "3F tap returns to IDLE");
        check(sink.countEventsPrefix("BTN:M:DOWN") == 1 && sink.countEventsPrefix("BTN:M:UP") == 1,
            "3F tap emits BTN_MIDDLE when 3F drag is OFF");
        check(sink.countEventsPrefix("BTN:L:") == 0 && sink.countEventsPrefix("BTN:R:") == 0,
            "3F tap emits zero stray L/R buttons");

        /* OEM 3-finger screenshot swipe when 3F-drag is OFF -> silently enters STATE_DRAIN with ZERO output */
        sink.clear();
        tp.onFingerDown(0, mm(10f), mm(20f), 500L);
        tp.onFingerDown(1, mm(20f), mm(20f), 508L);
        tp.onFingerDown(2, mm(30f), mm(20f), 516L);
        tp.onFingerMotion(0, mm(10f), mm(26f), 532L);
        tp.onFingerMotion(1, mm(20f), mm(26f), 532L);
        tp.onFingerMotion(2, mm(30f), mm(26f), 532L);
        tp.onFrame(532L);
        check(tp.getState() == TrackpadLogic.STATE_DRAIN, "3F swipe with drag OFF silently enters STATE_DRAIN");
        tp.onFingerUp(0, 560L);
        tp.onFingerUp(1, 570L);
        tp.onFingerUp(2, 580L);
        check(sink.events.isEmpty(), "OEM-safe 3F swipe emits ZERO buttons/moves/actions");

        /* Opt-in 3F MMB drag when threeFingerMmbDrag == true */
        sink.clear();
        tp.setThreeFingerMmbDrag(true);
        tp.onFingerDown(0, mm(10f), mm(20f), 1000L);
        tp.onFingerDown(1, mm(20f), mm(20f), 1008L);
        tp.onFingerDown(2, mm(30f), mm(20f), 1016L);
        tp.onFingerMotion(0, mm(15f), mm(20f), 1032L);
        tp.onFingerMotion(1, mm(25f), mm(20f), 1032L);
        tp.onFingerMotion(2, mm(35f), mm(20f), 1032L);
        tp.onFrame(1032L);
        check(tp.getState() == TrackpadLogic.STATE_3F_MMB_DRAG, "opt-in 3F swipe enters 3F_MMB_DRAG");
        check(sink.mmbStarts == 1 && sink.events.contains("BTN:M:DOWN") && sink.sumMoveX > 0f,
            "3F MMB drag fires MMB action, BTN_MIDDLE down, and motion");
        tp.onFingerUp(0, 1060L);
        check(sink.events.contains("BTN:M:UP") && sink.mmbEnds == 1, "lifting 1 finger ends 3F MMB drag");
        check(tp.getState() == TrackpadLogic.STATE_DRAIN, "remaining 2 fingers drain cleanly");
        tp.onFingerUp(1, 1070L);
        tp.onFingerUp(2, 1080L);
        check(tp.getState() == TrackpadLogic.STATE_IDLE, "back to IDLE after drain");
    }

    /* Suite 9: Real ModifierRailLogic integration (Shift+MMB, Ctrl+hover+click, locked Shift+drag, held Ctrl+scroll, cancel) */
    private static void testRealModifierRailIntegration() {
        List<Integer> wireMods = new ArrayList<>();
        ModifierRailLogic rail = new ModifierRailLogic(new ModifierRailLogic.Listener() {
            @Override public void onVirtualModifiersChanged(int mask) { wireMods.add(mask); }
            @Override public void onEscRequested() {}
            @Override public void onUndoRequested() {}
            @Override public void onRedoRequested() {}
            @Override public void onUnlockRequested() {}
            @Override public void onHapticLock() {}
            @Override public void onVisualStateChanged() {}
        });
        rail.setEnabled(true);

        List<String> log = new ArrayList<>();
        TrackpadLogic tp = makeLogic(new TrackpadLogic.Sink() {
            @Override public void onActionStarted(boolean isMmb) {
                log.add("START:" + (isMmb ? "MMB" : "STD") + ":MOD=" + rail.getActiveVirtualModMask());
                rail.onCanvasActionStarted();
            }
            @Override public void onActionEnded(boolean isMmb, boolean cancelled) {
                log.add("END:" + (isMmb ? "MMB" : "STD") + (cancelled ? ":CANCEL" : ":OK"));
                if (cancelled) rail.onCanvasActionCancelled();
                else rail.onCanvasActionEnded();
            }
            @Override public void onMoveDelta(float dxLog, float dyLog, long timeMs) {
                log.add("MOVE:MOD=" + rail.getActiveVirtualModMask());
            }
            @Override public void onButton(int button, boolean pressed, long timeMs) {
                log.add("BTN:" + button + ":" + (pressed ? "D" : "U") + ":MOD=" + rail.getActiveVirtualModMask());
            }
            @Override public void onScroll(float vDeltaLog, float hDeltaLog, long timeMs) {
                log.add("SCROLL:MOD=" + rail.getActiveVirtualModMask());
            }
            @Override public void onScrollStop(int axesMask, long timeMs) {}
            @Override public void onPinchBegin(long timeMs) {}
            @Override public void onPinchUpdate(float dxLog, float dyLog, float scale, float rotationDeg, long timeMs) {}
            @Override public void onPinchEnd(boolean cancelled, long timeMs) {}
        });

        /* 9a. Shift+MMB (Blender pan): zero dead-zone, immediate BTN_MIDDLE with MOD_SHIFT, both consumed on lift */
        rail.onSlotDown(ModifierRailLogic.SLOT_SHIFT, 100L);
        rail.onSlotUp(ModifierRailLogic.SLOT_SHIFT, 120L);
        rail.onSlotDown(ModifierRailLogic.SLOT_MMB, 140L);
        rail.onSlotUp(ModifierRailLogic.SLOT_MMB, 160L);
        log.clear();
        tp.onFingerDown(0, mm(10f), mm(10f), 200L, rail.isMmbActive());
        check(tp.getState() == TrackpadLogic.STATE_MMB_DRAG, "rail MMB armed enters STATE_MMB_DRAG immediately");
        check(log.contains("BTN:" + TrackpadLogic.BTN_MIDDLE + ":D:MOD=" + ModifierRailLogic.MOD_SHIFT),
            "BTN_MIDDLE down sent while Shift active");
        /* Even tiny 0.5mm move (below 1.6mm dead-zone) moves immediately in MMB drag */
        tp.onFingerMotion(0, mm(10.5f), mm(10f), 216L);
        tp.onFrame(216L);
        check(log.contains("MOVE:MOD=" + ModifierRailLogic.MOD_SHIFT), "zero dead-zone move in MMB drag with Shift");
        tp.onFingerUp(0, 240L);
        check(log.contains("BTN:" + TrackpadLogic.BTN_MIDDLE + ":U:MOD=" + ModifierRailLogic.MOD_SHIFT),
            "BTN_MIDDLE up sent before Shift consumed");
        check(rail.getSlotState(ModifierRailLogic.SLOT_SHIFT) == ModifierRailLogic.STATE_OFF
            && rail.getSlotState(ModifierRailLogic.SLOT_MMB) == ModifierRailLogic.STATE_OFF,
            "Shift+MMB oneshots both consumed after MMB drag");

        /* 9b. Ctrl+hover+click: hovering to aim preserves one-shot Ctrl, then tap performs Ctrl+Click and consumes Ctrl */
        rail.onSlotDown(ModifierRailLogic.SLOT_CTRL, 500L);
        rail.onSlotUp(ModifierRailLogic.SLOT_CTRL, 520L);
        log.clear();
        tp.onFingerDown(0, mm(10f), mm(10f), 600L, rail.isMmbActive());
        tp.onFingerMotion(0, mm(25f), mm(15f), 616L);
        tp.onFrame(616L);
        tp.onFingerUp(0, 640L);
        check(rail.getSlotState(ModifierRailLogic.SLOT_CTRL) == ModifierRailLogic.STATE_ONESHOT,
            "hovering to aim preserves one-shot Ctrl");
        check(rail.getActiveVirtualModMask() == ModifierRailLogic.MOD_CTRL, "MOD_CTRL still active on wire");
        /* Now tap to Ctrl+Click */
        tp.onFingerDown(0, mm(25f), mm(15f), 700L, rail.isMmbActive());
        tp.onFingerUp(0, 730L);
        check(log.contains("BTN:" + TrackpadLogic.BTN_LEFT + ":D:MOD=" + ModifierRailLogic.MOD_CTRL),
            "tap emits BTN_LEFT with MOD_CTRL active");
        check(rail.getSlotState(ModifierRailLogic.SLOT_CTRL) == ModifierRailLogic.STATE_OFF,
            "Ctrl+Click consumes one-shot Ctrl");

        /* 9c. Locked Shift + double-tap drag preserves Shift LOCKED */
        rail.onSlotDown(ModifierRailLogic.SLOT_SHIFT, 1000L);
        rail.onSlotLongPress(ModifierRailLogic.SLOT_SHIFT);
        rail.onSlotUp(ModifierRailLogic.SLOT_SHIFT, 1500L);
        check(rail.getSlotState(ModifierRailLogic.SLOT_SHIFT) == ModifierRailLogic.STATE_LOCKED, "Shift locked");
        tp.onFingerDown(0, mm(10f), mm(10f), 1600L, rail.isMmbActive());
        tp.onFingerUp(0, 1630L);
        tp.onFingerDown(0, mm(10f), mm(10f), 1700L, rail.isMmbActive());
        tp.onFingerMotion(0, mm(18f), mm(10f), 1720L);
        tp.onFrame(1720L);
        tp.onFingerUp(0, 1750L);
        check(rail.getSlotState(ModifierRailLogic.SLOT_SHIFT) == ModifierRailLogic.STATE_LOCKED,
            "locked Shift survives double-tap drag");
        /* Unlock Shift */
        rail.onSlotDown(ModifierRailLogic.SLOT_SHIFT, 1800L);
        rail.onSlotUp(ModifierRailLogic.SLOT_SHIFT, 1820L);
        check(rail.getSlotState(ModifierRailLogic.SLOT_SHIFT) == ModifierRailLogic.STATE_OFF, "Shift unlocked");

        /* 9d. Held Ctrl + 2F scroll -> releasing Ctrl goes straight to OFF (never leaks to ONESHOT) */
        rail.onSlotDown(ModifierRailLogic.SLOT_CTRL, 2000L);
        log.clear();
        tp.onFingerDown(0, mm(10f), mm(40f), 2050L, rail.isMmbActive());
        tp.onFingerDown(1, mm(25f), mm(40f), 2055L, rail.isMmbActive());
        tp.onFingerMotion(0, mm(10f), mm(34f), 2075L);
        tp.onFingerMotion(1, mm(25f), mm(34f), 2075L);
        tp.onFrame(2075L);
        check(log.contains("SCROLL:MOD=" + ModifierRailLogic.MOD_CTRL), "2F scroll emitted with held Ctrl");
        tp.onFingerUp(0, 2100L);
        tp.onFingerUp(1, 2110L);
        rail.onSlotUp(ModifierRailLogic.SLOT_CTRL, 2150L);
        check(rail.getSlotState(ModifierRailLogic.SLOT_CTRL) == ModifierRailLogic.STATE_OFF,
            "held Ctrl+scroll releases cleanly to OFF");

        /* 9e. Cancelled trackpad gesture preserves armed one-shot modifiers */
        rail.onSlotDown(ModifierRailLogic.SLOT_SHIFT, 3000L);
        rail.onSlotUp(ModifierRailLogic.SLOT_SHIFT, 3020L);
        rail.onSlotDown(ModifierRailLogic.SLOT_MMB, 3040L);
        rail.onSlotUp(ModifierRailLogic.SLOT_MMB, 3060L);
        tp.onFingerDown(0, mm(10f), mm(10f), 3100L, rail.isMmbActive());
        tp.cancel(3120L);
        check(rail.getSlotState(ModifierRailLogic.SLOT_SHIFT) == ModifierRailLogic.STATE_ONESHOT
            && rail.getSlotState(ModifierRailLogic.SLOT_MMB) == ModifierRailLogic.STATE_ONESHOT,
            "cancelled MMB drag preserves Shift and MMB ONESHOT");
        check(!wireMods.isEmpty(), "real ModifierRailLogic emitted wire modifiers");
    }

    /* Suite 10: Idempotent cancel/reset & defensive guards */
    private static void testIdempotentCancelResetAndGuards() {
        RecordingSink sink = new RecordingSink();
        TrackpadLogic tp = makeLogic(sink);

        /* Cancel while IDLE is a complete no-op */
        tp.cancel(100L);
        tp.reset(100L);
        check(sink.events.isEmpty(), "cancel/reset in IDLE emits nothing");

        /* Cancel mid-pinch emits pinchEnd(cancelled=true) and actionEnded(cancelled=true) exactly once */
        tp.setPinchSupported(true);
        tp.onFingerDown(0, mm(0f), mm(0f), 200L);
        tp.onFingerDown(1, mm(20f), mm(0f), 205L);
        tp.onFingerMotion(1, mm(26f), mm(0f), 225L);
        tp.onFrame(225L);
        sink.clear();
        tp.cancel(240L);
        check(sink.pinchEndCount == 1 && sink.lastPinchCancelled, "cancel emits pinchEnd(cancelled=true)");
        check(sink.actionEnds == 1 && sink.lastActionCancelled, "cancel emits actionEnded(cancelled=true)");
        check(tp.getState() == TrackpadLogic.STATE_IDLE && !tp.isActive(), "state reset to IDLE");
        sink.clear();
        tp.cancel(250L);
        tp.reset(260L);
        check(sink.events.isEmpty(), "second cancel/reset is strictly idempotent");

        /* Cancel mid-scroll emits scrollStop + actionEnded(cancelled=true) */
        tp.onFingerDown(0, mm(10f), mm(40f), 400L);
        tp.onFingerDown(1, mm(25f), mm(40f), 405L);
        tp.onFingerMotion(0, mm(10f), mm(35f), 425L);
        tp.onFingerMotion(1, mm(25f), mm(35f), 425L);
        tp.onFrame(425L);
        sink.clear();
        tp.cancel(440L);
        check(sink.scrollStopCount == 1 && sink.lastScrollStopMask == 1 && sink.lastActionCancelled,
            "cancel mid-scroll stops scroll and cancels action");

        /* Reset clears double-tap memory */
        tp.onFingerDown(0, mm(20f), mm(20f), 600L);
        tp.onFingerUp(0, 620L);
        tp.reset(630L);
        tp.onFingerDown(0, mm(20f), mm(20f), 680L);
        check(tp.getState() == TrackpadLogic.STATE_1F_PENDING, "reset clears double-tap memory");
        tp.onFingerUp(0, 700L);

        /* Defensive guards: NaN coords, unknown pid, >16 pointers */
        sink.clear();
        tp.onFingerDown(0, Float.NaN, 10f, 1000L);
        tp.onFingerMotion(99, 10f, 10f, 1010L);
        tp.onFingerUp(99, 1020L);
        check(tp.getState() == TrackpadLogic.STATE_IDLE && sink.events.isEmpty(), "NaN/unknown pid ignored cleanly");
        for (int i = 0; i < 20; i++) {
            tp.onFingerDown(i, mm(i * 2f), mm(10f), 1100L + i);
        }
        check(tp.getPointerCount() == TrackpadLogic.MAX_POINTERS, "pointer count capped at MAX_POINTERS");
        tp.reset(1200L);
        check(tp.getPointerCount() == 0 && tp.getState() == TrackpadLogic.STATE_IDLE, "reset clears all pointers");
    }

    public static void main(String[] args) {
        testDpiNormalizationAndAccelCurve();
        testDeadZoneAndSubPixelRetention();
        testHoverAndSingleTap();
        testDoubleTapDragAndTripleClick();
        testStaggeredTwoFingerRightClick();
        testTwoFingerScrollNaturalTraditionalAndDrain();
        testTwoFingerPinchDisambiguationAndHardLock();
        testThreeFingerTapSafeSwipeAndMmbDrag();
        testRealModifierRailIntegration();
        testIdempotentCancelResetAndGuards();
        System.out.println("TrackpadLogicTest: " + passed + " checks passed");
    }
}
