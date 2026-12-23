package today.honkai.oronix.input;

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
        final List<Integer> wheelSteps = new ArrayList<>();
        int actionStarts = 0;
        int actionEnds = 0;
        int mmbStarts = 0;
        int mmbEnds = 0;
        int singleTapCompletions = 0;
        float sumMoveX = 0f, sumMoveY = 0f;
        float sumScrollV = 0f, sumScrollH = 0f;
        int sumWheelSteps = 0;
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
            wheelSteps.clear();
            actionStarts = 0;
            actionEnds = 0;
            mmbStarts = 0;
            mmbEnds = 0;
            singleTapCompletions = 0;
            sumMoveX = 0f;
            sumMoveY = 0f;
            sumScrollV = 0f;
            sumScrollH = 0f;
            sumWheelSteps = 0;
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

        @Override
        public void onPinchWheelSteps(int discreteSteps, long timeMs) {
            wheelSteps.add(discreteSteps);
            sumWheelSteps += discreteSteps;
            events.add("PINCH_WHEEL:" + discreteSteps);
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
         * spanDelta = 6.0mm >= 2.6mm, centroidDelta = 3.0mm >= 2.2mm, 6.0 > 3.0 * 0.75 -> PINCH wins! */
        tp.onFingerDown(0, mm(0f), mm(0f), 100L);
        tp.onFingerDown(1, mm(20f), mm(0f), 105L);
        tp.onFingerMotion(1, mm(26f), mm(0f), 125L);
        tp.onFrame(125L);
        check(tp.getState() == TrackpadLogic.STATE_2F_PINCH, "pinch wins over scroll when spanDelta > 0.75*centroidDelta");
        check(sink.pinchBeginCount == 1 && sink.pinches.size() == 1 && sink.scrolls.isEmpty(),
            "pinch emits begin+update and zero scroll");
        checkNear(sink.pinches.get(0)[0], 3.0f * 6.0f, 0.05f, "pinch centroid pan uses 6.0 logPx/mm");
        checkNear(sink.pinches.get(0)[2], 26.0f / (20.0f + TrackpadLogic.PINCH_COMMIT_SPAN_DELTA_MM), 1e-3f,
            "pinch scale uses deadzone-subtracted baseSpan");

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

        /* Hard-lock in STATE_2F_SCROLL after grace window (> 260ms): expanding span never switches to pinch */
        sink.clear();
        tp.onFingerDown(0, mm(10f), mm(20f), 1000L);
        tp.onFingerDown(1, mm(25f), mm(20f), 1005L);
        tp.onFingerMotion(0, mm(10f), mm(24f), 1025L);
        tp.onFingerMotion(1, mm(25f), mm(24f), 1025L);
        tp.onFrame(1025L);
        check(tp.getState() == TrackpadLogic.STATE_2F_SCROLL, "parallel swipe commits STATE_2F_SCROLL");
        tp.onFingerMotion(0, mm(0f), mm(24f), 1300L);
        tp.onFingerMotion(1, mm(50f), mm(24f), 1300L);
        tp.onFrame(1300L);
        check(tp.getState() == TrackpadLogic.STATE_2F_SCROLL && sink.pinchBeginCount == 0,
            "hard-locked in STATE_2F_SCROLL after grace window despite huge span expansion");
        tp.onFingerUp(0, 1320L);
        tp.onFingerUp(1, 1330L);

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

    /* Suite 11: Pinch mode API, clamping, tuned disambiguation, and smooth deadzone-subtracted scale */
    private static void testPinchModeApiAndSmoothDeadzoneScale() {
        RecordingSink sink = new RecordingSink();
        TrackpadLogic tp = makeLogic(sink);

        /* Mode constants & API compatibility */
        check(TrackpadLogic.PINCH_MODE_OFF == 0, "PINCH_MODE_OFF == 0");
        check(TrackpadLogic.PINCH_MODE_NATIVE == 1, "PINCH_MODE_NATIVE == 1");
        check(TrackpadLogic.PINCH_MODE_WHEEL_FALLBACK == 2, "PINCH_MODE_WHEEL_FALLBACK == 2");
        check(tp.getPinchMode() == TrackpadLogic.PINCH_MODE_OFF && !tp.isPinchSupported(),
            "default pinchMode is OFF");

        tp.setPinchSupported(true);
        check(tp.getPinchMode() == TrackpadLogic.PINCH_MODE_NATIVE && tp.isPinchSupported(),
            "setPinchSupported(true) delegates to PINCH_MODE_NATIVE");
        tp.setPinchSupported(false);
        check(tp.getPinchMode() == TrackpadLogic.PINCH_MODE_OFF && !tp.isPinchSupported(),
            "setPinchSupported(false) delegates to PINCH_MODE_OFF");

        tp.setPinchMode(TrackpadLogic.PINCH_MODE_WHEEL_FALLBACK);
        check(tp.getPinchMode() == TrackpadLogic.PINCH_MODE_WHEEL_FALLBACK && tp.isPinchSupported(),
            "PINCH_MODE_WHEEL_FALLBACK sets mode=2 and isPinchSupported()==true");
        tp.setPinchMode(-1);
        check(tp.getPinchMode() == TrackpadLogic.PINCH_MODE_OFF && !tp.isPinchSupported(),
            "mode < 0 clamps to PINCH_MODE_OFF");
        tp.setPinchMode(3);
        check(tp.getPinchMode() == TrackpadLogic.PINCH_MODE_OFF, "mode > 2 clamps to PINCH_MODE_OFF");
        tp.setPinchMode(Integer.MIN_VALUE);
        check(tp.getPinchMode() == TrackpadLogic.PINCH_MODE_OFF, "MIN_VALUE clamps to PINCH_MODE_OFF");
        tp.setPinchMode(Integer.MAX_VALUE);
        check(tp.getPinchMode() == TrackpadLogic.PINCH_MODE_OFF, "MAX_VALUE clamps to PINCH_MODE_OFF");

        /* Exact commit threshold spread: startSpan=20mm -> curSpan=22.6mm => scale == 1.0 (zero snap) */
        tp.setPinchMode(TrackpadLogic.PINCH_MODE_NATIVE);
        sink.clear();
        tp.onFingerDown(0, mm(10f), mm(20f), 100L);
        tp.onFingerDown(1, mm(30f), mm(20f), 105L);
        tp.onFingerMotion(0, mm(8.7f), mm(20f), 120L);
        tp.onFingerMotion(1, mm(31.3f), mm(20f), 120L);
        tp.onFrame(120L);
        check(tp.getState() == TrackpadLogic.STATE_2F_PINCH, "exact 2.6mm spread commits pinch");
        check(sink.pinchBeginCount == 1 && sink.pinches.size() == 1, "emits begin+update");
        checkNear(sink.pinches.get(0)[2], 1.0f, 1e-4f, "exact spread threshold scale == 1.0 (zero snap)");
        /* Subsequent expansion scales smoothly from baseSpan 22.6mm */
        tp.onFingerMotion(0, mm(6.7f), mm(20f), 140L);
        tp.onFingerMotion(1, mm(33.3f), mm(20f), 140L);
        tp.onFrame(140L);
        checkNear(sink.pinches.get(1)[2], 26.6f / 22.6f, 1e-3f, "follow-up spread scale == 26.6/22.6");
        tp.onFingerUp(0, 160L);
        tp.onFingerUp(1, 170L);

        /* Exact commit threshold pinch-in: startSpan=20mm -> curSpan=17.4mm => scale == 1.0 (zero snap) */
        sink.clear();
        tp.onFingerDown(0, mm(10f), mm(20f), 300L);
        tp.onFingerDown(1, mm(30f), mm(20f), 305L);
        tp.onFingerMotion(0, mm(11.3f), mm(20f), 320L);
        tp.onFingerMotion(1, mm(28.7f), mm(20f), 320L);
        tp.onFrame(320L);
        check(tp.getState() == TrackpadLogic.STATE_2F_PINCH, "exact 2.6mm pinch-in commits pinch");
        checkNear(sink.pinches.get(0)[2], 1.0f, 1e-4f, "exact pinch-in threshold scale == 1.0 (zero snap)");
        tp.onFingerUp(0, 340L);
        tp.onFingerUp(1, 350L);

        /* Large single-frame spread and pinch-in reflect exact excess above deadzone */
        sink.clear();
        tp.onFingerDown(0, mm(10f), mm(20f), 500L);
        tp.onFingerDown(1, mm(30f), mm(20f), 505L);
        tp.onFingerMotion(0, mm(6f), mm(20f), 520L);
        tp.onFingerMotion(1, mm(34f), mm(20f), 520L); /* span = 28mm, baseSpan = 22.6mm */
        tp.onFrame(520L);
        checkNear(sink.pinches.get(0)[2], 28.0f / 22.6f, 1e-3f, "large spread step scale == 28.0/22.6");
        tp.onFingerUp(0, 540L);
        tp.onFingerUp(1, 550L);

        sink.clear();
        tp.onFingerDown(0, mm(10f), mm(20f), 700L);
        tp.onFingerDown(1, mm(30f), mm(20f), 705L);
        tp.onFingerMotion(0, mm(14f), mm(20f), 720L);
        tp.onFingerMotion(1, mm(26f), mm(20f), 720L); /* span = 12mm, baseSpan = 17.4mm */
        tp.onFrame(720L);
        checkNear(sink.pinches.get(0)[2], 12.0f / 17.4f, 1e-3f, "large pinch-in step scale == 12.0/17.4");
        tp.onFingerUp(0, 740L);
        tp.onFingerUp(1, 750L);

        /* Tuned pan+pinch ratio (0.75): spanDelta=2.8mm >= 2.6mm, centDelta=3.5mm -> 2.8 > 3.5*0.75 (=2.625) -> PINCH */
        sink.clear();
        tp.onFingerDown(0, mm(10f), mm(20f), 900L);
        tp.onFingerDown(1, mm(30f), mm(20f), 905L);
        tp.onFingerMotion(0, mm(12.1f), mm(20f), 920L);
        tp.onFingerMotion(1, mm(34.9f), mm(20f), 920L); /* cx moved +3.5mm, span 20 -> 22.8mm (+2.8mm) */
        tp.onFrame(920L);
        check(tp.getState() == TrackpadLogic.STATE_2F_PINCH, "pan+pinch with ratio 2.8/3.5=0.80 > 0.75 commits pinch");
        tp.onFingerUp(0, 940L);
        tp.onFingerUp(1, 950L);

        /* Natural scroll with slight finger drift: centDelta=4.0mm, spanDelta=2.7mm -> 2.7 <= 4.0*0.75 (=3.0) -> SCROLL */
        sink.clear();
        tp.onFingerDown(0, mm(10f), mm(20f), 1100L);
        tp.onFingerDown(1, mm(30f), mm(20f), 1105L);
        tp.onFingerMotion(0, mm(12.65f), mm(20f), 1120L);
        tp.onFingerMotion(1, mm(35.35f), mm(20f), 1120L); /* cx moved +4.0mm, span 20 -> 22.7mm (+2.7mm) */
        tp.onFrame(1120L);
        check(tp.getState() == TrackpadLogic.STATE_2F_SCROLL, "scroll with 2.7/4.0=0.675 <= 0.75 commits scroll");
        tp.onFingerUp(0, 1140L);
        tp.onFingerUp(1, 1150L);
    }

    /* Suite 12: Early scroll-to-pinch grace promotion and post-window / post-distance hard-lock */
    private static void testEarlyScrollToPinchPromotionAndHardLock() {
        RecordingSink sink = new RecordingSink();
        TrackpadLogic tp = makeLogic(sink);
        tp.setPinchMode(TrackpadLogic.PINCH_MODE_NATIVE);

        /* 12a. Exact threshold promotion within grace window: emits onScrollStop, keeps single balanced action */
        tp.onFingerDown(0, mm(10f), mm(20f), 100L);
        tp.onFingerDown(1, mm(25f), mm(20f), 105L); /* startSpan = 15mm */
        tp.onFingerMotion(0, mm(10f), mm(24f), 125L);
        tp.onFingerMotion(1, mm(25f), mm(24f), 125L); /* parallel vertical scroll -> STATE_2F_SCROLL */
        tp.onFrame(125L);
        check(tp.getState() == TrackpadLogic.STATE_2F_SCROLL, "enters STATE_2F_SCROLL first");
        check(sink.actionStarts == 1 && sink.actionEnds == 0 && !sink.scrolls.isEmpty(),
            "scroll starts single action and emits scroll");

        /* 40ms later, expand span by exact 4.0mm (15 -> 19mm) with zero extra centroid movement */
        tp.onFingerMotion(0, mm(8f), mm(24f), 165L);
        tp.onFingerMotion(1, mm(27f), mm(24f), 165L);
        tp.onFrame(165L);
        check(tp.getState() == TrackpadLogic.STATE_2F_PINCH, "promotes early scroll to STATE_2F_PINCH");
        check(sink.scrollStopCount == 1 && sink.lastScrollStopMask == 1,
            "promotion emits onScrollStop for active vertical axis");
        check(sink.actionStarts == 1 && sink.actionEnds == 0,
            "promotion keeps actionActive continuous with ZERO duplicate action end/start");
        check(sink.pinchBeginCount == 1 && sink.pinches.size() == 1, "promotion emits pinchBegin + initial update");
        checkNear(sink.pinches.get(0)[0], 0f, 1e-5f, "promotion frame pan dx == 0");
        checkNear(sink.pinches.get(0)[1], 0f, 1e-5f, "promotion frame pan dy == 0");
        checkNear(sink.pinches.get(0)[2], 1.0f, 1e-4f, "promotion at exact 4.0mm threshold => scale == 1.0");
        checkNear(sink.pinches.get(0)[3], 0f, 1e-5f, "promotion frame drot == 0");

        /* Follow-up pinch scales smoothly from promoted baseSpan = 19.0mm */
        tp.onFingerMotion(0, mm(6f), mm(24f), 185L);
        tp.onFingerMotion(1, mm(29f), mm(24f), 185L); /* span = 23mm */
        tp.onFrame(185L);
        checkNear(sink.pinches.get(1)[2], 23.0f / 19.0f, 1e-3f, "post-promotion scale == 23/19");
        tp.onFingerUp(0, 200L);
        check(sink.pinchEndCount == 1 && !sink.lastPinchCancelled, "lift ends promoted pinch cleanly");
        check(sink.actionStarts == 1 && sink.actionEnds == 1, "single balanced action start/end across scroll->pinch");
        check(sink.scrollStopCount == 1, "no duplicate onScrollStop on lift");
        tp.onFingerUp(1, 210L);

        /* 12b. Large single-frame spread promotion reflects excess above 4.0mm deadzone */
        sink.clear();
        tp.onFingerDown(0, mm(10f), mm(20f), 400L);
        tp.onFingerDown(1, mm(25f), mm(20f), 405L);
        tp.onFingerMotion(0, mm(10f), mm(24f), 420L);
        tp.onFingerMotion(1, mm(25f), mm(24f), 420L);
        tp.onFrame(420L);
        tp.onFingerMotion(0, mm(6f), mm(24f), 450L);
        tp.onFingerMotion(1, mm(29f), mm(24f), 450L); /* span 15 -> 23mm, baseSpan = 19mm */
        tp.onFrame(450L);
        check(tp.getState() == TrackpadLogic.STATE_2F_PINCH, "large jump promotes to pinch");
        checkNear(sink.pinches.get(0)[2], 23.0f / 19.0f, 1e-3f, "large promotion excess scale == 23/19");
        tp.onFingerUp(0, 470L);
        tp.onFingerUp(1, 480L);

        /* 12c. Pinch-in promotion uses dir = -1.0f */
        sink.clear();
        tp.onFingerDown(0, mm(10f), mm(20f), 600L);
        tp.onFingerDown(1, mm(30f), mm(20f), 605L); /* span = 20mm */
        tp.onFingerMotion(0, mm(10f), mm(24f), 620L);
        tp.onFingerMotion(1, mm(30f), mm(24f), 620L);
        tp.onFrame(620L);
        tp.onFingerMotion(0, mm(13f), mm(24f), 650L);
        tp.onFingerMotion(1, mm(27f), mm(24f), 650L); /* span 20 -> 14mm, baseSpan = 20 - 4 = 16mm */
        tp.onFrame(650L);
        check(tp.getState() == TrackpadLogic.STATE_2F_PINCH, "pinch-in promotes to pinch");
        checkNear(sink.pinches.get(0)[2], 14.0f / 16.0f, 1e-3f, "pinch-in promotion scale == 14/16");
        tp.onFingerUp(0, 670L);
        tp.onFingerUp(1, 680L);

        /* 12d. Scroll-to-pinch promotion in PINCH_MODE_WHEEL_FALLBACK */
        sink.clear();
        tp.setPinchMode(TrackpadLogic.PINCH_MODE_WHEEL_FALLBACK);
        tp.onFingerDown(0, mm(10f), mm(20f), 900L);
        tp.onFingerDown(1, mm(25f), mm(20f), 905L);
        tp.onFingerMotion(0, mm(10f), mm(24f), 920L);
        tp.onFingerMotion(1, mm(25f), mm(24f), 920L);
        tp.onFrame(920L);
        check(tp.getState() == TrackpadLogic.STATE_2F_SCROLL && sink.actionStarts == 1, "wheel fallback starts scroll");
        tp.onFingerMotion(0, mm(5f), mm(24f), 950L);
        tp.onFingerMotion(1, mm(30f), mm(24f), 950L); /* span 15 -> 25mm, baseSpan = 19mm, ln(25/19)=0.274 => -2 steps */
        tp.onFrame(950L);
        check(tp.getState() == TrackpadLogic.STATE_2F_PINCH, "wheel fallback promotes scroll to pinch");
        check(sink.scrollStopCount == 1 && sink.pinchBeginCount == 0 && sink.pinches.isEmpty(),
            "wheel fallback promotion stops scroll and emits zero native pinch events");
        check(sink.sumWheelSteps == -2, "wheel fallback promotion emits -2 zoom-in steps on entry");
        check(sink.actionStarts == 1 && sink.actionEnds == 0, "wheel fallback promotion preserves single action");
        tp.onFingerUp(0, 970L);
        tp.onFingerUp(1, 980L);
        check(sink.actionStarts == 1 && sink.actionEnds == 1 && sink.pinchEndCount == 0,
            "wheel fallback promoted pinch closes single action with zero onPinchEnd");

        /* 12e. Exact grace window boundary (dt == 260ms, scrollPathMm == 12.0mm) is STILL eligible */
        sink.clear();
        tp.setPinchMode(TrackpadLogic.PINCH_MODE_NATIVE);
        tp.onFingerDown(0, mm(10f), mm(20f), 1200L);
        tp.onFingerDown(1, mm(25f), mm(20f), 1205L);
        tp.onFingerMotion(0, mm(10f), mm(24f), 1220L);
        tp.onFingerMotion(1, mm(25f), mm(24f), 1220L); /* scrollEntryTimeMs = 1220L */
        tp.onFrame(1220L);
        /* Scroll 12.0mm vertically -> scrollPathMm == 12.0mm, then expand span by 15mm (> 12*0.8=9.6) at dt == 260ms */
        tp.onFingerMotion(0, mm(10f), mm(36f), 1300L);
        tp.onFingerMotion(1, mm(25f), mm(36f), 1300L);
        tp.onFrame(1300L);
        check(tp.getState() == TrackpadLogic.STATE_2F_SCROLL, "12.0mm scroll still in STATE_2F_SCROLL");
        tp.onFingerMotion(0, mm(2.5f), mm(36f), 1480L); /* dt == 260L, dx=0, dy=0 -> scrollPathMm stays 12.0mm */
        tp.onFingerMotion(1, mm(32.5f), mm(36f), 1480L); /* span 15 -> 30mm (delta 15 > 12*0.8) */
        tp.onFrame(1480L);
        check(tp.getState() == TrackpadLogic.STATE_2F_PINCH, "exact dt==260ms and scrollPath==12mm still promotes");
        tp.onFingerUp(0, 1500L);
        tp.onFingerUp(1, 1510L);

        /* 12f. Hard-lock AFTER > 260ms (dt == 261ms, even with 0mm extra scroll) */
        sink.clear();
        tp.onFingerDown(0, mm(10f), mm(20f), 2000L);
        tp.onFingerDown(1, mm(25f), mm(20f), 2005L);
        tp.onFingerMotion(0, mm(10f), mm(24f), 2020L);
        tp.onFingerMotion(1, mm(25f), mm(24f), 2020L); /* scrollEntryTimeMs = 2020L */
        tp.onFrame(2020L);
        tp.onFingerMotion(0, mm(0f), mm(24f), 2281L); /* dt = 261ms > 260ms */
        tp.onFingerMotion(1, mm(35f), mm(24f), 2281L); /* huge +20mm span delta */
        tp.onFrame(2281L);
        check(tp.getState() == TrackpadLogic.STATE_2F_SCROLL && sink.pinchBeginCount == 0 && sink.scrollStopCount == 0,
            "hard-locked in STATE_2F_SCROLL at dt=261ms (> 260ms)");
        tp.onFingerUp(0, 2300L);
        tp.onFingerUp(1, 2310L);

        /* 12g. Hard-lock AFTER > 12mm scroll path (even well within 260ms window) */
        sink.clear();
        tp.onFingerDown(0, mm(10f), mm(20f), 3000L);
        tp.onFingerDown(1, mm(25f), mm(20f), 3005L);
        tp.onFingerMotion(0, mm(10f), mm(24f), 3020L);
        tp.onFingerMotion(1, mm(25f), mm(24f), 3020L);
        tp.onFrame(3020L);
        /* Two 6.5mm scroll steps = 13.0mm > 12.0mm within 40ms */
        tp.onFingerMotion(0, mm(10f), mm(30.5f), 3040L);
        tp.onFingerMotion(1, mm(25f), mm(30.5f), 3040L);
        tp.onFrame(3040L);
        tp.onFingerMotion(0, mm(10f), mm(37.0f), 3060L);
        tp.onFingerMotion(1, mm(25f), mm(37.0f), 3060L);
        tp.onFrame(3060L);
        /* Now huge +30mm span expansion at dt=60ms */
        tp.onFingerMotion(0, mm(-5f), mm(37.0f), 3080L);
        tp.onFingerMotion(1, mm(40f), mm(37.0f), 3080L);
        tp.onFrame(3080L);
        check(tp.getState() == TrackpadLogic.STATE_2F_SCROLL && sink.pinchBeginCount == 0 && sink.scrollStopCount == 0,
            "hard-locked in STATE_2F_SCROLL after > 12mm scroll path");
        tp.onFingerUp(0, 3100L);
        tp.onFingerUp(1, 3110L);

        /* 12h. Promotion when zero scroll was emitted yet (exact 2.2mm scroll commit) does NOT emit spurious onScrollStop */
        sink.clear();
        tp.onFingerDown(0, mm(10f), mm(20f), 4000L);
        tp.onFingerDown(1, mm(25f), mm(20f), 4005L);
        tp.onFingerMotion(0, mm(10f), mm(22.2f), 4020L);
        tp.onFingerMotion(1, mm(25f), mm(22.2f), 4020L); /* exact 2.2mm -> excess=0 -> scrollAxesMask==0 */
        tp.onFrame(4020L);
        check(tp.getState() == TrackpadLogic.STATE_2F_SCROLL && sink.scrolls.isEmpty(),
            "exact 2.2mm enters scroll with scrollAxesMask==0");
        tp.onFingerMotion(0, mm(6f), mm(22.2f), 4050L);
        tp.onFingerMotion(1, mm(29f), mm(22.2f), 4050L);
        tp.onFrame(4050L);
        check(tp.getState() == TrackpadLogic.STATE_2F_PINCH && sink.scrollStopCount == 0 && sink.pinchBeginCount == 1,
            "promotion with scrollAxesMask==0 omits spurious onScrollStop");
        tp.onFingerUp(0, 4070L);
        tp.onFingerUp(1, 4080L);

        /* 12i. PINCH_MODE_OFF and startSpan < 6mm never promote */
        sink.clear();
        tp.setPinchMode(TrackpadLogic.PINCH_MODE_OFF);
        tp.onFingerDown(0, mm(10f), mm(20f), 5000L);
        tp.onFingerDown(1, mm(25f), mm(20f), 5005L);
        tp.onFingerMotion(0, mm(10f), mm(24f), 5020L);
        tp.onFingerMotion(1, mm(25f), mm(24f), 5020L);
        tp.onFrame(5020L);
        tp.onFingerMotion(0, mm(0f), mm(24f), 5040L);
        tp.onFingerMotion(1, mm(35f), mm(24f), 5040L);
        tp.onFrame(5040L);
        check(tp.getState() == TrackpadLogic.STATE_2F_SCROLL && sink.pinchBeginCount == 0,
            "PINCH_MODE_OFF never promotes scroll to pinch");
        tp.onFingerUp(0, 5060L);
        tp.onFingerUp(1, 5070L);

        sink.clear();
        tp.setPinchMode(TrackpadLogic.PINCH_MODE_NATIVE);
        tp.onFingerDown(0, mm(10f), mm(20f), 6000L);
        tp.onFingerDown(1, mm(14f), mm(20f), 6005L); /* startSpan=4mm < 6mm */
        tp.onFingerMotion(0, mm(10f), mm(24f), 6020L);
        tp.onFingerMotion(1, mm(14f), mm(24f), 6020L);
        tp.onFrame(6020L);
        tp.onFingerMotion(0, mm(2f), mm(24f), 6040L);
        tp.onFingerMotion(1, mm(22f), mm(24f), 6040L);
        tp.onFrame(6040L);
        check(tp.getState() == TrackpadLogic.STATE_2F_SCROLL && sink.pinchBeginCount == 0,
            "startSpan < 6mm never promotes scroll to pinch");
        tp.onFingerUp(0, 6060L);
        tp.onFingerUp(1, 6070L);
    }

    /* Suite 13: PINCH_MODE_WHEEL_FALLBACK zoom in/out, direction reversal, clamping, cancel, and mode isolation */
    private static void testPinchWheelFallbackMode() {
        RecordingSink sink = new RecordingSink();
        TrackpadLogic tp = makeLogic(sink);
        tp.setPinchMode(TrackpadLogic.PINCH_MODE_WHEEL_FALLBACK);

        /* 13a. Exact threshold entry emits 0 wheel steps (smooth deadzone), then zoom IN (<0) & reversal to zoom OUT (>0) */
        tp.onFingerDown(0, mm(10f), mm(20f), 100L);
        tp.onFingerDown(1, mm(30f), mm(20f), 105L); /* startSpan = 20mm */
        tp.onFingerMotion(0, mm(8.7f), mm(20f), 120L);
        tp.onFingerMotion(1, mm(31.3f), mm(20f), 120L); /* curSpan = 22.6mm == pinchBaseSpanMm */
        tp.onFrame(120L);
        check(tp.getState() == TrackpadLogic.STATE_2F_PINCH && tp.isGestureEngaged(),
            "wheel fallback enters STATE_2F_PINCH and engages gesture");
        check(sink.actionStarts == 1 && sink.actionEnds == 0, "wheel fallback starts action");
        check(sink.pinchBeginCount == 0 && sink.pinches.isEmpty() && sink.pinchEndCount == 0,
            "wheel fallback emits ZERO native pinch callbacks on entry");
        check(sink.wheelSteps.isEmpty(), "exact deadzone threshold emits zero initial wheel steps");

        /* Spread by ~10.6% (22.6 -> 25.0mm, ln(25/22.6) = 0.1009 >= 0.095) -> emits -1 (zoom IN) */
        tp.onFingerMotion(0, mm(7.5f), mm(20f), 140L);
        tp.onFingerMotion(1, mm(32.5f), mm(20f), 140L);
        tp.onFrame(140L);
        check(sink.wheelSteps.size() == 1 && sink.wheelSteps.get(0) == -1,
            "spread ~10.6% emits discreteSteps == -1 (zoom IN)");

        /* Spread further (25.0 -> 30.5mm, ln(30.5/25.0) = 0.1989 + rem 0.0059 = 0.2048 -> -2 steps) */
        tp.onFingerMotion(0, mm(4.75f), mm(20f), 160L);
        tp.onFingerMotion(1, mm(35.25f), mm(20f), 160L);
        tp.onFrame(160L);
        check(sink.wheelSteps.size() == 2 && sink.wheelSteps.get(1) == -2,
            "continued spread emits -2 (zoom IN)");

        /* Direction reversal: pinch back 30.5 -> 27.0mm (ln(27.0/30.5) = -0.1219 + rem 0.0148 = -0.1071 -> +1 step!) */
        tp.onFingerMotion(0, mm(6.5f), mm(20f), 180L);
        tp.onFingerMotion(1, mm(33.5f), mm(20f), 180L);
        tp.onFrame(180L);
        check(sink.wheelSteps.size() == 3 && sink.wheelSteps.get(2) == 1,
            "immediate direction reversal responds with +1 (zoom OUT)");

        /* Continued zoom OUT: 27.0 -> 21.0mm (ln(21.0/27.0) = -0.2513 + rem -0.0121 = -0.2634 -> +2 steps) */
        tp.onFingerMotion(0, mm(9.5f), mm(20f), 200L);
        tp.onFingerMotion(1, mm(30.5f), mm(20f), 200L);
        tp.onFrame(200L);
        check(sink.wheelSteps.size() == 4 && sink.wheelSteps.get(3) == 2,
            "continued pinch-in emits +2 (zoom OUT)");

        /* Lift: balanced actionEnded(cancelled=false), ZERO onPinchEnd */
        tp.onFingerUp(0, 220L);
        check(sink.actionStarts == 1 && sink.actionEnds == 1 && !sink.lastActionCancelled,
            "wheel fallback lift closes action cleanly");
        check(sink.pinchBeginCount == 0 && sink.pinches.isEmpty() && sink.pinchEndCount == 0,
            "wheel fallback never emits native pinch begin/update/end on lift");
        tp.onFingerUp(1, 230L);

        /* 13b. Clamping to [-4, +4] per frame and sub-1mm span safety */
        sink.clear();
        tp.onFingerDown(0, mm(50f), mm(50f), 500L);
        tp.onFingerDown(1, mm(70f), mm(50f), 505L); /* startSpan = 20mm */
        tp.onFingerMotion(0, mm(0f), mm(50f), 520L);
        tp.onFingerMotion(1, mm(100f), mm(50f), 520L); /* span = 100mm, ln(100/22.6)/0.095 ~= 15.6 -> clamped to -4 */
        tp.onFrame(520L);
        check(sink.wheelSteps.size() == 1 && sink.wheelSteps.get(0) == -4,
            "huge single-frame spread clamped to -4 steps");

        /* Cancel mid-wheel-fallback pinch: actionEnded(cancelled=true), ZERO onPinchEnd */
        tp.cancel(540L);
        check(sink.actionStarts == 1 && sink.actionEnds == 1 && sink.lastActionCancelled,
            "cancel mid-wheel-fallback closes action with cancelled=true");
        check(sink.pinchBeginCount == 0 && sink.pinches.isEmpty() && sink.pinchEndCount == 0,
            "cancel mid-wheel-fallback emits ZERO native pinch begin/update/end");

        /* Positive clamping (+4) on huge pinch-in and sub-1mm span guard */
        sink.clear();
        tp.onFingerDown(0, mm(0f), mm(50f), 700L);
        tp.onFingerDown(1, mm(100f), mm(50f), 705L); /* startSpan = 100mm */
        tp.onFingerMotion(0, mm(45f), mm(50f), 720L);
        tp.onFingerMotion(1, mm(55f), mm(50f), 720L); /* span = 10mm, baseSpan=97.4mm, ln(10/97.4)/0.095 ~= -23.9 -> +4 */
        tp.onFrame(720L);
        check(sink.wheelSteps.size() == 1 && sink.wheelSteps.get(0) == 4,
            "huge single-frame pinch-in clamped to +4 steps");
        /* Sub-1mm span must not emit NaN or crash */
        tp.onFingerMotion(0, mm(49.8f), mm(50f), 740L);
        tp.onFingerMotion(1, mm(50.2f), mm(50f), 740L); /* span = 0.4mm < 1.0mm */
        tp.onFrame(740L);
        check(sink.wheelSteps.size() == 1, "sub-1mm span ignored cleanly in wheel fallback");
        tp.onFingerUp(0, 760L);
        tp.onFingerUp(1, 770L);

        /* 13c. Mid-gesture setPinchMode isolation (WHEEL_FALLBACK -> NATIVE and NATIVE -> WHEEL_FALLBACK / OFF) */
        sink.clear();
        tp.setPinchMode(TrackpadLogic.PINCH_MODE_WHEEL_FALLBACK);
        tp.onFingerDown(0, mm(10f), mm(20f), 1000L);
        tp.onFingerDown(1, mm(30f), mm(20f), 1005L);
        tp.onFingerMotion(0, mm(8.7f), mm(20f), 1020L);
        tp.onFingerMotion(1, mm(31.3f), mm(20f), 1020L);
        tp.onFrame(1020L);
        /* Switch mode to NATIVE mid-gesture: active gesture MUST stay WHEEL_FALLBACK */
        tp.setPinchMode(TrackpadLogic.PINCH_MODE_NATIVE);
        tp.onFingerMotion(0, mm(6f), mm(20f), 1040L);
        tp.onFingerMotion(1, mm(34f), mm(20f), 1040L);
        tp.onFrame(1040L);
        tp.onFingerUp(0, 1060L);
        tp.onFingerUp(1, 1070L);
        check(!sink.wheelSteps.isEmpty() && sink.pinchBeginCount == 0 && sink.pinches.isEmpty() && sink.pinchEndCount == 0,
            "mid-gesture mode switch WHEEL_FALLBACK->NATIVE does not leak native callbacks");
        check(sink.actionStarts == 1 && sink.actionEnds == 1, "balanced action across mid-gesture switch");

        /* Next gesture uses NATIVE; switch mid-gesture to WHEEL_FALLBACK -> active gesture MUST stay NATIVE */
        sink.clear();
        tp.onFingerDown(0, mm(10f), mm(20f), 1200L);
        tp.onFingerDown(1, mm(30f), mm(20f), 1205L);
        tp.onFingerMotion(0, mm(8.7f), mm(20f), 1220L);
        tp.onFingerMotion(1, mm(31.3f), mm(20f), 1220L);
        tp.onFrame(1220L);
        tp.setPinchMode(TrackpadLogic.PINCH_MODE_WHEEL_FALLBACK);
        tp.onFingerMotion(0, mm(6f), mm(20f), 1240L);
        tp.onFingerMotion(1, mm(34f), mm(20f), 1240L);
        tp.onFrame(1240L);
        tp.onFingerUp(0, 1260L);
        tp.onFingerUp(1, 1270L);
        check(sink.pinchBeginCount == 1 && sink.pinches.size() == 2 && sink.pinchEndCount == 1 && sink.wheelSteps.isEmpty(),
            "mid-gesture mode switch NATIVE->WHEEL_FALLBACK keeps balanced native begin/update/end");
        check(sink.actionStarts == 1 && sink.actionEnds == 1, "balanced action for native->wheel switch");
    }

    /* Suite 14: Two-finger-only mode (PEN_ONLY graphics tablet lock) & isGestureEngaged() */
    private static void testTwoFingerOnlyModeAndGestureEngaged() {
        RecordingSink sink = new RecordingSink();
        TrackpadLogic tp = makeLogic(sink);
        tp.setPinchMode(TrackpadLogic.PINCH_MODE_NATIVE);
        tp.setTapClickEnabled(true);
        tp.setThreeFingerMmbDrag(true);

        check(!tp.isTwoFingerOnly(), "twoFingerOnly defaults to false");
        check(!tp.isGestureEngaged(), "IDLE => isGestureEngaged() == false");

        /* 14a. Verify isGestureEngaged() across normal (non-twoFingerOnly) states */
        tp.onFingerDown(0, mm(10f), mm(10f), 100L);
        check(tp.getState() == TrackpadLogic.STATE_1F_PENDING && !tp.isGestureEngaged(),
            "1F_PENDING => not engaged");
        tp.onFingerMotion(0, mm(15f), mm(10f), 120L);
        tp.onFrame(120L);
        check(tp.getState() == TrackpadLogic.STATE_1F_MOVE && tp.isGestureEngaged(),
            "1F_MOVE => engaged");
        tp.onFingerUp(0, 140L);
        check(!tp.isGestureEngaged(), "back to IDLE => not engaged");

        /* 1F_DRAG_PENDING -> 1F_DRAG -> DRAIN */
        tp.onFingerDown(0, mm(10f), mm(10f), 200L);
        tp.onFingerUp(0, 230L);
        tp.onFingerDown(0, mm(10f), mm(10f), 300L);
        check(tp.getState() == TrackpadLogic.STATE_1F_DRAG_PENDING && !tp.isGestureEngaged(),
            "1F_DRAG_PENDING => not engaged");
        tp.onFingerMotion(0, mm(13f), mm(10f), 320L);
        tp.onFrame(320L);
        check(tp.getState() == TrackpadLogic.STATE_1F_DRAG && tp.isGestureEngaged(),
            "1F_DRAG => engaged");
        tp.onFingerDown(1, mm(30f), mm(30f), 330L);
        tp.onFingerUp(0, 340L);
        check(tp.getState() == TrackpadLogic.STATE_DRAIN && !tp.isGestureEngaged(),
            "DRAIN => not engaged");
        tp.onFingerUp(1, 350L);

        /* MMB_DRAG */
        tp.onFingerDown(0, mm(10f), mm(10f), 400L, true);
        check(tp.getState() == TrackpadLogic.STATE_MMB_DRAG && tp.isGestureEngaged(),
            "MMB_DRAG => engaged");
        tp.onFingerUp(0, 420L);

        /* 3F_PENDING -> 3F_PENDING_RELEASE, and 3F_MMB_DRAG */
        tp.onFingerDown(0, mm(10f), mm(10f), 500L);
        tp.onFingerDown(1, mm(20f), mm(10f), 505L);
        tp.onFingerDown(2, mm(30f), mm(10f), 510L);
        check(tp.getState() == TrackpadLogic.STATE_3F_PENDING && !tp.isGestureEngaged(),
            "3F_PENDING => not engaged");
        tp.onFingerUp(0, 520L);
        check(tp.getState() == TrackpadLogic.STATE_3F_PENDING_RELEASE && !tp.isGestureEngaged(),
            "3F_PENDING_RELEASE => not engaged");
        tp.onFingerUp(1, 530L);
        tp.onFingerUp(2, 540L);

        tp.onFingerDown(0, mm(10f), mm(10f), 600L);
        tp.onFingerDown(1, mm(20f), mm(10f), 605L);
        tp.onFingerDown(2, mm(30f), mm(10f), 610L);
        tp.onFingerMotion(0, mm(15f), mm(10f), 625L);
        tp.onFingerMotion(1, mm(25f), mm(10f), 625L);
        tp.onFingerMotion(2, mm(35f), mm(10f), 625L);
        tp.onFrame(625L);
        check(tp.getState() == TrackpadLogic.STATE_3F_MMB_DRAG && tp.isGestureEngaged(),
            "3F_MMB_DRAG => engaged");
        tp.onFingerUp(0, 640L);
        tp.onFingerUp(1, 645L);
        tp.onFingerUp(2, 650L);

        /* 14b. Enable twoFingerOnly == true: 1F tap, move, double-tap-drag, mmbArmed emit ZERO events */
        /* First perform a normal 1F tap right before enabling twoFingerOnly to verify double-tap memory is ignored/cleared */
        tp.onFingerDown(0, mm(20f), mm(20f), 900L);
        tp.onFingerUp(0, 930L);
        tp.setTwoFingerOnly(true);
        check(tp.isTwoFingerOnly(), "twoFingerOnly enabled");
        sink.clear();

        /* Immediate down inside old double-tap window + huge drag motion -> ZERO events, not engaged */
        tp.onFingerDown(0, mm(20f), mm(20f), 980L);
        check(tp.getState() == TrackpadLogic.STATE_1F_PENDING && !tp.isGestureEngaged(),
            "twoFingerOnly ignores prior tap memory and stays 1F_PENDING (not engaged)");
        tp.onFingerMotion(0, mm(45f), mm(20f), 1000L);
        tp.onFrame(1000L);
        check(tp.getState() == TrackpadLogic.STATE_1F_PENDING && !tp.isGestureEngaged(),
            "twoFingerOnly 1F 25mm move stays 1F_PENDING and never engages");
        tp.onFingerUp(0, 1020L);
        check(tp.getState() == TrackpadLogic.STATE_IDLE && !tp.isGestureEngaged(), "lift returns to IDLE");
        check(sink.events.isEmpty() && sink.singleTapCompletions == 0,
            "twoFingerOnly 1F move/tap emits ZERO events");

        /* Rapid double-tap-drag attempt in twoFingerOnly -> ZERO events */
        tp.onFingerDown(0, mm(20f), mm(20f), 1100L);
        tp.onFingerUp(0, 1130L);
        tp.onFingerDown(0, mm(20f), mm(20f), 1180L);
        check(tp.getState() == TrackpadLogic.STATE_1F_PENDING && !tp.isGestureEngaged(),
            "twoFingerOnly 2nd rapid tap stays 1F_PENDING (never 1F_DRAG_PENDING)");
        tp.onFingerMotion(0, mm(30f), mm(20f), 1200L);
        tp.onFrame(1200L);
        tp.onFingerUp(0, 1220L);
        check(sink.events.isEmpty() && sink.singleTapCompletions == 0,
            "twoFingerOnly double-tap-drag emits ZERO events");

        /* mmbArmed == true in twoFingerOnly -> ignored, stays 1F_PENDING, ZERO events */
        tp.onFingerDown(0, mm(20f), mm(20f), 1400L, true);
        check(tp.getState() == TrackpadLogic.STATE_1F_PENDING && !tp.isGestureEngaged(),
            "twoFingerOnly ignores mmbArmed and stays 1F_PENDING");
        tp.onFingerMotion(0, mm(30f), mm(20f), 1420L);
        tp.onFrame(1420L);
        tp.onFingerUp(0, 1440L);
        check(sink.events.isEmpty(), "twoFingerOnly mmbArmed emits ZERO events");

        /* 14c. 2F tap in twoFingerOnly -> ZERO right-click, never engaged */
        tp.onFingerDown(0, mm(20f), mm(20f), 1600L);
        tp.onFingerDown(1, mm(35f), mm(20f), 1610L);
        check(tp.getState() == TrackpadLogic.STATE_2F_PENDING && !tp.isGestureEngaged(),
            "twoFingerOnly 2F down enters 2F_PENDING (not engaged)");
        tp.onFingerUp(0, 1640L);
        check(tp.getState() == TrackpadLogic.STATE_2F_PENDING_RELEASE && !tp.isGestureEngaged(),
            "twoFingerOnly 2F partial lift -> 2F_PENDING_RELEASE (not engaged)");
        tp.onFingerUp(1, 1660L);
        check(tp.getState() == TrackpadLogic.STATE_IDLE && sink.events.isEmpty(),
            "twoFingerOnly 2F tap emits ZERO BTN_RIGHT events");

        /* 14d. 3rd finger in twoFingerOnly (even with threeFingerMmbDrag == true) -> silently drains with ZERO events */
        tp.onFingerDown(0, mm(10f), mm(20f), 1800L);
        tp.onFingerDown(1, mm(25f), mm(20f), 1805L);
        tp.onFingerDown(2, mm(40f), mm(20f), 1810L);
        check(tp.getState() == TrackpadLogic.STATE_DRAIN && !tp.isGestureEngaged(),
            "twoFingerOnly 3rd finger silently enters STATE_DRAIN (never 3F_PENDING)");
        tp.onFingerMotion(0, mm(20f), mm(20f), 1830L);
        tp.onFingerMotion(1, mm(35f), mm(20f), 1830L);
        tp.onFingerMotion(2, mm(50f), mm(20f), 1830L);
        tp.onFrame(1830L);
        tp.onFingerUp(0, 1850L);
        tp.onFingerUp(1, 1860L);
        tp.onFingerUp(2, 1870L);
        check(tp.getState() == TrackpadLogic.STATE_IDLE && sink.events.isEmpty(),
            "twoFingerOnly 3F swipe/tap emits ZERO events");

        /* 14e. Resting/drifting finger 1 + finger 2 landing -> clean 2F native pinch, 2F wheel-fallback pinch, and 2F scroll */
        sink.clear();
        tp.setPinchMode(TrackpadLogic.PINCH_MODE_NATIVE);
        tp.onFingerDown(0, mm(0f), mm(20f), 2000L);
        tp.onFingerMotion(0, mm(10f), mm(20f), 2050L); /* finger 0 drifts 10mm before finger 1 lands */
        tp.onFrame(2050L);
        check(sink.events.isEmpty() && !tp.isGestureEngaged(), "drifting finger 0 emits nothing");
        tp.onFingerDown(1, mm(30f), mm(20f), 2100L); /* anchors reset to (10,20) & (30,20) -> startSpan = 20mm */
        check(tp.getState() == TrackpadLogic.STATE_2F_PENDING && !tp.isGestureEngaged(),
            "2nd finger lands -> 2F_PENDING not yet engaged");
        tp.onFingerMotion(0, mm(7f), mm(20f), 2120L);
        tp.onFingerMotion(1, mm(33f), mm(20f), 2120L); /* span 20 -> 26mm */
        tp.onFrame(2120L);
        check(tp.getState() == TrackpadLogic.STATE_2F_PINCH && tp.isGestureEngaged(),
            "twoFingerOnly 2F native pinch engages cleanly from reset anchors");
        checkNear(sink.pinches.get(0)[2], 26.0f / 22.6f, 1e-3f,
            "twoFingerOnly native pinch scale anchored at finger 0 drifted position");
        tp.onFingerUp(0, 2140L);
        check(tp.getState() == TrackpadLogic.STATE_DRAIN && !tp.isGestureEngaged(),
            "after pinch lift, DRAIN is not engaged");
        tp.onFingerUp(1, 2150L);
        check(sink.pinchBeginCount == 1 && sink.pinchEndCount == 1 && sink.actionStarts == 1 && sink.actionEnds == 1,
            "twoFingerOnly native pinch balanced");

        /* 2F wheel-fallback pinch in twoFingerOnly */
        sink.clear();
        tp.setPinchMode(TrackpadLogic.PINCH_MODE_WHEEL_FALLBACK);
        tp.onFingerDown(0, mm(10f), mm(20f), 2400L);
        tp.onFingerMotion(0, mm(15f), mm(20f), 2420L);
        tp.onFrame(2420L);
        tp.onFingerDown(1, mm(35f), mm(20f), 2440L); /* startSpan = 20mm */
        tp.onFingerMotion(0, mm(11f), mm(20f), 2460L);
        tp.onFingerMotion(1, mm(39f), mm(20f), 2460L); /* span 20 -> 28mm, baseSpan=22.6mm -> ln(28/22.6)=0.214 => -2 */
        tp.onFrame(2460L);
        check(tp.getState() == TrackpadLogic.STATE_2F_PINCH && tp.isGestureEngaged(),
            "twoFingerOnly 2F wheel fallback engages cleanly");
        check(sink.sumWheelSteps == -2 && sink.pinchBeginCount == 0 && sink.pinchEndCount == 0,
            "twoFingerOnly wheel fallback emits -2 steps and zero native pinch events");
        tp.onFingerUp(0, 2480L);
        tp.onFingerUp(1, 2490L);
        check(sink.actionStarts == 1 && sink.actionEnds == 1, "twoFingerOnly wheel fallback balanced");

        /* 2F scroll in twoFingerOnly */
        sink.clear();
        tp.onFingerDown(0, mm(10f), mm(40f), 2700L);
        tp.onFingerMotion(0, mm(12f), mm(42f), 2720L);
        tp.onFrame(2720L);
        tp.onFingerDown(1, mm(27f), mm(42f), 2740L);
        check(tp.getState() == TrackpadLogic.STATE_2F_PENDING && !tp.isGestureEngaged(),
            "2F scroll pending not engaged");
        tp.onFingerMotion(0, mm(12f), mm(36f), 2760L);
        tp.onFingerMotion(1, mm(27f), mm(36f), 2760L);
        tp.onFrame(2760L);
        check(tp.getState() == TrackpadLogic.STATE_2F_SCROLL && tp.isGestureEngaged(),
            "twoFingerOnly 2F scroll engages cleanly");
        check(sink.sumScrollV > 0f && sink.actionStarts == 1, "twoFingerOnly 2F scroll emits scroll");
        tp.onFingerUp(0, 2780L);
        check(!tp.isGestureEngaged() && sink.scrollStopCount == 1 && sink.actionEnds == 1,
            "twoFingerOnly 2F scroll ends cleanly");
        tp.onFingerUp(1, 2790L);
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
        testPinchModeApiAndSmoothDeadzoneScale();
        testEarlyScrollToPinchPromotionAndHardLock();
        testPinchWheelFallbackMode();
        testTwoFingerOnlyModeAndGestureEngaged();
        System.out.println("TrackpadLogicTest: " + passed + " checks passed");
    }
}
