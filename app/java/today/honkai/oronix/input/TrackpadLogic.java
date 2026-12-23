package today.honkai.oronix.input;

/**
 * Pure-JVM relative trackpad gesture & pointer acceleration engine for single-screen touch input.
 * Zero android.* / org.json.* imports, zero per-event heap allocations, and deterministic timeMs
 * so the entire state machine runs directly under host JVM tests.
 */
final class TrackpadLogic {
    static final int BTN_LEFT = 0x110;
    static final int BTN_RIGHT = 0x111;
    static final int BTN_MIDDLE = 0x112;

    static final int MAX_POINTERS = 16;

    static final int STATE_IDLE = 0;
    static final int STATE_1F_PENDING = 1;
    static final int STATE_1F_MOVE = 2;
    static final int STATE_1F_DRAG_PENDING = 3;
    static final int STATE_1F_DRAG = 4;
    static final int STATE_MMB_DRAG = 5;
    static final int STATE_2F_PENDING = 6;
    static final int STATE_2F_PENDING_RELEASE = 7;
    static final int STATE_2F_SCROLL = 8;
    static final int STATE_2F_PINCH = 9;
    static final int STATE_3F_PENDING = 10;
    static final int STATE_3F_PENDING_RELEASE = 11;
    static final int STATE_3F_MMB_DRAG = 12;
    static final int STATE_DRAIN = 13;

    static final float MIN_VALID_DPI = 72.0f;
    static final float MAX_VALID_DPI = 1200.0f;
    static final float DEFAULT_DPI = 320.0f;
    static final float MM_PER_INCH = 25.4f;

    static final float MIN_SENSITIVITY = 0.5f;
    static final float MAX_SENSITIVITY = 2.5f;
    static final float DEFAULT_SENSITIVITY = 1.0f;

    static final float VEL_EMA_TAU_MS = 20.0f;
    static final long VEL_PAUSE_RESET_MS = 80L;

    static final float PTR_GAIN_ZERO = 3.5f;
    static final float PTR_GAIN_MID = 8.0f;
    static final float PTR_GAIN_MAX = 38.0f;
    static final float PTR_SPEED_KNEE_1 = 25.0f;
    static final float PTR_SPEED_KNEE_2 = 320.0f;

    static final float QUANTUM_LOG_PX = 0.25f;
    static final float INV_QUANTUM = 4.0f;

    static final float DEAD_ZONE_MM = 1.6f;
    static final float DRAG_SLOP_MM = 1.2f;
    static final long DOUBLE_TAP_WINDOW_MS = 280L;
    static final float DOUBLE_TAP_MAX_DIST_MM = 12.0f;
    static final long TAP_1F_MAX_DURATION_MS = 280L;

    static final float TAP_2F_MAX_MOVE_MM = 2.5f;
    static final long TAP_2F_MAX_DURATION_MS = 280L;
    static final float SCROLL_COMMIT_MM = 2.2f;
    static final float SCROLL_GAIN_MIN = 8.5f;
    static final float SCROLL_GAIN_MAX = 20.0f;
    static final float SCROLL_SPEED_MIN = 20.0f;
    static final float SCROLL_SPEED_MAX = 220.0f;
    static final float SCROLL_CROSS_GATE_LO = 0.25f;
    static final float SCROLL_CROSS_GATE_HI = 0.50f;

    static final int PINCH_MODE_OFF = 0;
    static final int PINCH_MODE_NATIVE = 1;
    static final int PINCH_MODE_WHEEL_FALLBACK = 2;

    static final float PINCH_MIN_START_SPAN_MM = 6.0f;
    static final float PINCH_COMMIT_SPAN_DELTA_MM = 2.6f;
    static final float PINCH_SPAN_CENTROID_RATIO = 0.75f;
    static final float PINCH_PAN_GAIN_LOG_PX_PER_MM = 6.0f;
    static final float PINCH_PROMOTE_SPAN_DELTA_MM = 4.0f;
    static final float PINCH_PROMOTE_MAX_SCROLL_MM = 12.0f;
    static final long PINCH_PROMOTE_WINDOW_MS = 260L;
    static final float PINCH_PROMOTE_SPAN_CENTROID_RATIO = 0.80f;
    static final float PINCH_WHEEL_STEP_LOG = 0.095f;
    static final int PINCH_WHEEL_MAX_STEPS_PER_FRAME = 4;

    static final float TAP_3F_MAX_MOVE_MM = 2.5f;
    static final long TAP_3F_MAX_DURATION_MS = 280L;
    static final float THREE_FINGER_COMMIT_MM = 2.2f;

    interface Sink {
        void onActionStarted(boolean isMmb);
        void onActionEnded(boolean isMmb, boolean cancelled);
        void onMoveDelta(float dxLog, float dyLog, long timeMs);
        void onButton(int button, boolean pressed, long timeMs);
        default void onSingleLeftTapCompleted(long timeMs) {}
        void onScroll(float vDeltaLog, float hDeltaLog, long timeMs);
        void onScrollStop(int axesMask, long timeMs);
        void onPinchBegin(long timeMs);
        void onPinchUpdate(float dxLog, float dyLog, float scale, float rotationDeg, long timeMs);
        void onPinchEnd(boolean cancelled, long timeMs);
        default void onPinchWheelSteps(int discreteSteps, long timeMs) {}
    }

    private final Sink sink;

    /* Display & user preferences */
    private float effXDpi = DEFAULT_DPI;
    private float effYDpi = DEFAULT_DPI;
    private float mmPerPxX = MM_PER_INCH / DEFAULT_DPI;
    private float mmPerPxY = MM_PER_INCH / DEFAULT_DPI;
    private float sensitivity = DEFAULT_SENSITIVITY;
    private boolean naturalScroll = true;
    private boolean tapClickEnabled = true;
    private boolean threeFingerMmbDrag = false;
    private int pinchMode = PINCH_MODE_OFF;
    private boolean twoFingerOnly = false;

    /* Active finger tracking (fixed arrays, zero heap allocation) */
    private final int[] pids = new int[MAX_POINTERS];
    private final float[] xs = new float[MAX_POINTERS];
    private final float[] ys = new float[MAX_POINTERS];
    private final float[] anchorXs = new float[MAX_POINTERS];
    private final float[] anchorYs = new float[MAX_POINTERS];
    private int ptrCount = 0;

    /* State machine */
    private int state = STATE_IDLE;
    private int primaryPid = -1;
    private float primaryDownX = 0f, primaryDownY = 0f;
    private float prevX = 0f, prevY = 0f;
    private boolean motionDirty = false;
    private long gestureStartTimeMs = 0L;

    /* 1F double-tap-and-drag memory */
    private boolean hasLastSingleTap = false;
    private long lastSingleTapUpMs = 0L;
    private float lastSingleTapX = 0f, lastSingleTapY = 0f;

    /* 2F / 3F gesture anchors */
    private boolean twoFingerTapEligible = false;
    private boolean threeFingerTapEligible = false;
    private float anchorCx = 0f, anchorCy = 0f;
    private float prevCx = 0f, prevCy = 0f;
    private float startSpanMm = 0f;
    private float prevAngleDeg = 0f;
    private float pinchBaseSpanMm = 0f;
    private float pinchWheelPrevSpanMm = 0f;
    private float pinchWheelLogAccum = 0f;
    private long scrollEntryTimeMs = 0L;
    private float scrollEntrySpanMm = 0f;
    private float scrollEntryCx = 0f, scrollEntryCy = 0f;
    private float scrollPathMm = 0f;
    private boolean scrollPromotionLocked = false;

    /* Velocity EMA & sub-pixel remainder retention */
    private float emaVelMmPerSec = 0f;
    private long lastVelTimeMs = -1L;
    private float ptrRemX = 0f, ptrRemY = 0f;
    private float scrollRemV = 0f, scrollRemH = 0f;

    /* Active output tracking for guaranteed balanced cleanup */
    private boolean actionActive = false;
    private boolean actionIsMmb = false;
    private int heldButton = 0;
    private boolean pinchActive = false;
    private int pinchActiveMode = PINCH_MODE_OFF;
    private int scrollAxesMask = 0;

    TrackpadLogic(Sink sink) {
        this.sink = sink;
    }

    static float sanitizeDpi(float dpi, float fallbackDensity) {
        if (Float.isFinite(dpi) && dpi >= MIN_VALID_DPI && dpi <= MAX_VALID_DPI) {
            return dpi;
        }
        if (Float.isFinite(fallbackDensity) && fallbackDensity > 0f) {
            float fb = fallbackDensity * 160.0f;
            if (Float.isFinite(fb) && fb >= MIN_VALID_DPI && fb <= MAX_VALID_DPI) {
                return fb;
            }
        }
        return DEFAULT_DPI;
    }

    static float clampSensitivity(float sens) {
        if (!Float.isFinite(sens)) return DEFAULT_SENSITIVITY;
        return Math.max(MIN_SENSITIVITY, Math.min(MAX_SENSITIVITY, sens));
    }

    static float pointerGainLogPxPerMm(float speedMmPerSec) {
        if (!Float.isFinite(speedMmPerSec)) {
            return speedMmPerSec > 0f ? PTR_GAIN_MAX : PTR_GAIN_ZERO;
        }
        if (speedMmPerSec <= 0f) return PTR_GAIN_ZERO;
        if (speedMmPerSec <= PTR_SPEED_KNEE_1) {
            return PTR_GAIN_ZERO + (PTR_GAIN_MID - PTR_GAIN_ZERO) * (speedMmPerSec / PTR_SPEED_KNEE_1);
        }
        if (speedMmPerSec >= PTR_SPEED_KNEE_2) {
            return PTR_GAIN_MAX;
        }
        float t = (speedMmPerSec - PTR_SPEED_KNEE_1) / (PTR_SPEED_KNEE_2 - PTR_SPEED_KNEE_1);
        float u = 0.5f * t + 0.5f * t * t * (3.0f - 2.0f * t);
        return PTR_GAIN_MID + (PTR_GAIN_MAX - PTR_GAIN_MID) * u;
    }

    static float scrollGainLogPxPerMm(float speedMmPerSec) {
        if (!Float.isFinite(speedMmPerSec)) {
            return speedMmPerSec > 0f ? SCROLL_GAIN_MAX : SCROLL_GAIN_MIN;
        }
        if (speedMmPerSec <= SCROLL_SPEED_MIN) return SCROLL_GAIN_MIN;
        if (speedMmPerSec >= SCROLL_SPEED_MAX) return SCROLL_GAIN_MAX;
        float t = (speedMmPerSec - SCROLL_SPEED_MIN) / (SCROLL_SPEED_MAX - SCROLL_SPEED_MIN);
        float u = t * t * (3.0f - 2.0f * t);
        return SCROLL_GAIN_MIN + (SCROLL_GAIN_MAX - SCROLL_GAIN_MIN) * u;
    }

    static float clampPinchScale(float scale) {
        if (!Float.isFinite(scale) || scale <= 0.01f) return 0.01f;
        if (scale > 100.0f) return 100.0f;
        return scale;
    }

    static float wrapAngleDeg(float deg) {
        if (!Float.isFinite(deg)) return 0f;
        while (deg > 180.0f) deg -= 360.0f;
        while (deg <= -180.0f) deg += 360.0f;
        return deg;
    }

    void setDisplayMetrics(float xdpi, float ydpi, float fallbackDensity) {
        effXDpi = sanitizeDpi(xdpi, fallbackDensity);
        effYDpi = sanitizeDpi(ydpi, fallbackDensity);
        mmPerPxX = MM_PER_INCH / effXDpi;
        mmPerPxY = MM_PER_INCH / effYDpi;
    }

    void setSensitivity(float sens) {
        this.sensitivity = clampSensitivity(sens);
    }

    void setNaturalScroll(boolean naturalScroll) {
        this.naturalScroll = naturalScroll;
    }

    void setTapClickEnabled(boolean tapClickEnabled) {
        this.tapClickEnabled = tapClickEnabled;
        if (!tapClickEnabled) clearLastSingleTap();
    }

    void setThreeFingerMmbDrag(boolean enabled) {
        this.threeFingerMmbDrag = enabled;
    }

    void setPinchMode(int mode) {
        if (mode == PINCH_MODE_NATIVE || mode == PINCH_MODE_WHEEL_FALLBACK) {
            this.pinchMode = mode;
        } else {
            this.pinchMode = PINCH_MODE_OFF;
        }
    }

    int getPinchMode() { return pinchMode; }

    void setPinchSupported(boolean supported) {
        setPinchMode(supported ? PINCH_MODE_NATIVE : PINCH_MODE_OFF);
    }

    void setTwoFingerOnly(boolean twoFingerOnly) {
        this.twoFingerOnly = twoFingerOnly;
        if (twoFingerOnly) clearLastSingleTap();
    }

    boolean isTwoFingerOnly() { return twoFingerOnly; }

    float getEffectiveXDpi() { return effXDpi; }
    float getEffectiveYDpi() { return effYDpi; }
    float getMmPerPxX() { return mmPerPxX; }
    float getMmPerPxY() { return mmPerPxY; }
    float getSensitivity() { return sensitivity; }
    boolean isNaturalScroll() { return naturalScroll; }
    boolean isTapClickEnabled() { return tapClickEnabled; }
    boolean isThreeFingerMmbDrag() { return threeFingerMmbDrag; }
    boolean isPinchSupported() { return pinchMode != PINCH_MODE_OFF; }
    int getState() { return state; }
    int getPointerCount() { return ptrCount; }
    boolean isActive() { return state != STATE_IDLE || ptrCount > 0 || actionActive || heldButton != 0 || pinchActive || scrollAxesMask != 0; }
    boolean isGestureEngaged() {
        return actionActive
                || state == STATE_1F_MOVE
                || state == STATE_1F_DRAG
                || state == STATE_MMB_DRAG
                || state == STATE_2F_SCROLL
                || state == STATE_2F_PINCH
                || state == STATE_3F_MMB_DRAG;
    }
    float getEmaVelocityMmPerSec() { return emaVelMmPerSec; }
    float getPtrRemX() { return ptrRemX; }
    float getPtrRemY() { return ptrRemY; }
    float getScrollRemV() { return scrollRemV; }
    float getScrollRemH() { return scrollRemH; }

    void onFingerDown(int pid, float xPx, float yPx, long timeMs) {
        onFingerDown(pid, xPx, yPx, timeMs, false);
    }

    void onFingerDown(int pid, float xPx, float yPx, long timeMs, boolean mmbArmed) {
        if (!Float.isFinite(xPx) || !Float.isFinite(yPx)) return;
        int idx = findPointer(pid);
        if (idx >= 0) {
            xs[idx] = xPx;
            ys[idx] = yPx;
            return;
        }
        if (ptrCount >= MAX_POINTERS) return;
        int newIdx = ptrCount++;
        pids[newIdx] = pid;
        xs[newIdx] = xPx;
        ys[newIdx] = yPx;
        anchorXs[newIdx] = xPx;
        anchorYs[newIdx] = yPx;

        switch (state) {
            case STATE_IDLE: {
                resetRemainders();
                resetVelocity(timeMs);
                primaryPid = pid;
                primaryDownX = xPx;
                primaryDownY = yPx;
                prevX = xPx;
                prevY = yPx;
                gestureStartTimeMs = timeMs;
                motionDirty = false;
                if (twoFingerOnly) {
                    clearLastSingleTap();
                    state = STATE_1F_PENDING;
                } else if (mmbArmed) {
                    clearLastSingleTap();
                    state = STATE_MMB_DRAG;
                    beginAction(true);
                    pressButton(BTN_MIDDLE, timeMs);
                } else if (isDoubleTapDragCandidate(xPx, yPx, timeMs)) {
                    state = STATE_1F_DRAG_PENDING;
                } else {
                    state = STATE_1F_PENDING;
                }
                return;
            }
            case STATE_1F_PENDING:
            case STATE_1F_DRAG_PENDING: {
                clearLastSingleTap();
                if (ptrCount == 2) {
                    enterTwoFingerPending(!twoFingerOnly, timeMs);
                } else if (ptrCount == 3) {
                    if (twoFingerOnly) {
                        enterDrain(timeMs);
                    } else {
                        enterThreeFingerPending(true, timeMs);
                    }
                } else {
                    enterDrain(timeMs);
                }
                return;
            }
            case STATE_1F_MOVE: {
                clearLastSingleTap();
                resetRemainders();
                if (ptrCount == 2) {
                    enterTwoFingerPending(false, timeMs);
                } else if (ptrCount == 3) {
                    if (twoFingerOnly) {
                        enterDrain(timeMs);
                    } else {
                        enterThreeFingerPending(false, timeMs);
                    }
                } else {
                    enterDrain(timeMs);
                }
                return;
            }
            case STATE_2F_PENDING: {
                clearLastSingleTap();
                if (ptrCount == 3) {
                    if (twoFingerOnly) {
                        enterDrain(timeMs);
                    } else {
                        enterThreeFingerPending(twoFingerTapEligible, timeMs);
                    }
                } else {
                    enterDrain(timeMs);
                }
                return;
            }
            case STATE_2F_PENDING_RELEASE:
            case STATE_3F_PENDING:
            case STATE_3F_PENDING_RELEASE: {
                clearLastSingleTap();
                enterDrain(timeMs);
                return;
            }
            case STATE_2F_SCROLL: {
                finishScroll(timeMs, false);
                enterDrain(timeMs);
                return;
            }
            case STATE_2F_PINCH: {
                finishPinch(timeMs, false);
                enterDrain(timeMs);
                return;
            }
            case STATE_3F_MMB_DRAG: {
                finishMmbDrag(timeMs, false);
                enterDrain(timeMs);
                return;
            }
            case STATE_1F_DRAG:
            case STATE_MMB_DRAG:
            case STATE_DRAIN:
            default:
                /* Active 1F drag / rail MMB drag ignores secondary fingers; primary lift releases immediately. */
                return;
        }
    }

    void onFingerMotion(int pid, float xPx, float yPx, long timeMs) {
        if (!Float.isFinite(xPx) || !Float.isFinite(yPx)) return;
        int idx = findPointer(pid);
        if (idx < 0) return;
        xs[idx] = xPx;
        ys[idx] = yPx;
        motionDirty = true;
    }

    void onFrame(long timeMs) {
        if (!motionDirty) return;
        motionDirty = false;
        if (ptrCount <= 0) return;

        switch (state) {
            case STATE_1F_PENDING: {
                int idx = findPointer(primaryPid);
                if (idx < 0) return;
                float curX = xs[idx], curY = ys[idx];
                if (twoFingerOnly) {
                    prevX = curX;
                    prevY = curY;
                    return;
                }
                float stepDxMm = (curX - prevX) * mmPerPxX;
                float stepDyMm = (curY - prevY) * mmPerPxY;
                prevX = curX;
                prevY = curY;
                updateVelocity(stepDxMm, stepDyMm, timeMs);

                float totalDxMm = (curX - primaryDownX) * mmPerPxX;
                float totalDyMm = (curY - primaryDownY) * mmPerPxY;
                float distMm = hypotf(totalDxMm, totalDyMm);
                if (distMm >= DEAD_ZONE_MM) {
                    clearLastSingleTap();
                    state = STATE_1F_MOVE;
                    float excessMm = distMm - DEAD_ZONE_MM;
                    if (excessMm > 0f) {
                        float ratio = excessMm / distMm;
                        emitPointerMove(totalDxMm * ratio, totalDyMm * ratio, timeMs);
                    }
                }
                return;
            }
            case STATE_1F_MOVE: {
                int idx = findPointer(primaryPid);
                if (idx < 0) return;
                float curX = xs[idx], curY = ys[idx];
                float dxMm = (curX - prevX) * mmPerPxX;
                float dyMm = (curY - prevY) * mmPerPxY;
                prevX = curX;
                prevY = curY;
                updateVelocity(dxMm, dyMm, timeMs);
                emitPointerMove(dxMm, dyMm, timeMs);
                return;
            }
            case STATE_1F_DRAG_PENDING: {
                int idx = findPointer(primaryPid);
                if (idx < 0) return;
                float curX = xs[idx], curY = ys[idx];
                if (twoFingerOnly) {
                    prevX = curX;
                    prevY = curY;
                    return;
                }
                float stepDxMm = (curX - prevX) * mmPerPxX;
                float stepDyMm = (curY - prevY) * mmPerPxY;
                prevX = curX;
                prevY = curY;
                updateVelocity(stepDxMm, stepDyMm, timeMs);

                float totalDxMm = (curX - primaryDownX) * mmPerPxX;
                float totalDyMm = (curY - primaryDownY) * mmPerPxY;
                float distMm = hypotf(totalDxMm, totalDyMm);
                if (distMm >= DRAG_SLOP_MM) {
                    clearLastSingleTap();
                    state = STATE_1F_DRAG;
                    beginAction(false);
                    pressButton(BTN_LEFT, timeMs);
                    float excessMm = distMm - DRAG_SLOP_MM;
                    if (excessMm > 0f) {
                        float ratio = excessMm / distMm;
                        emitPointerMove(totalDxMm * ratio, totalDyMm * ratio, timeMs);
                    }
                }
                return;
            }
            case STATE_1F_DRAG:
            case STATE_MMB_DRAG: {
                int idx = findPointer(primaryPid);
                if (idx < 0) return;
                float curX = xs[idx], curY = ys[idx];
                float dxMm = (curX - prevX) * mmPerPxX;
                float dyMm = (curY - prevY) * mmPerPxY;
                prevX = curX;
                prevY = curY;
                updateVelocity(dxMm, dyMm, timeMs);
                emitPointerMove(dxMm, dyMm, timeMs);
                return;
            }
            case STATE_2F_PENDING: {
                if (ptrCount != 2) return;
                float cx = centroidX();
                float cy = centroidY();
                float stepDxMm = (cx - prevCx) * mmPerPxX;
                float stepDyMm = (cy - prevCy) * mmPerPxY;
                updateVelocity(stepDxMm, stepDyMm, timeMs);

                if (twoFingerTapEligible && maxPointerDriftMm() > TAP_2F_MAX_MOVE_MM) {
                    twoFingerTapEligible = false;
                }

                float curSpanMm = spanMm(0, 1);
                float spanDeltaMm = Math.abs(curSpanMm - startSpanMm);
                float centDxMm = (cx - anchorCx) * mmPerPxX;
                float centDyMm = (cy - anchorCy) * mmPerPxY;
                float centDeltaMm = hypotf(centDxMm, centDyMm);

                /* Test pinch BEFORE scroll so intentional pinch is never stolen by scroll. */
                if (pinchMode != PINCH_MODE_OFF && startSpanMm >= PINCH_MIN_START_SPAN_MM
                        && spanDeltaMm >= PINCH_COMMIT_SPAN_DELTA_MM
                        && spanDeltaMm > centDeltaMm * PINCH_SPAN_CENTROID_RATIO) {
                    twoFingerTapEligible = false;
                    clearLastSingleTap();
                    float angle = angleDeg(0, 1);
                    float drot = wrapAngleDeg(angle - prevAngleDeg);
                    prevAngleDeg = angle;
                    prevCx = cx;
                    prevCy = cy;
                    float panDxLog = centDxMm * PINCH_PAN_GAIN_LOG_PX_PER_MM;
                    float panDyLog = centDyMm * PINCH_PAN_GAIN_LOG_PX_PER_MM;
                    enterPinch(curSpanMm, startSpanMm, PINCH_COMMIT_SPAN_DELTA_MM,
                            panDxLog, panDyLog, drot, timeMs);
                    return;
                }

                if (centDeltaMm >= SCROLL_COMMIT_MM) {
                    twoFingerTapEligible = false;
                    clearLastSingleTap();
                    state = STATE_2F_SCROLL;
                    scrollAxesMask = 0;
                    scrollRemV = 0f;
                    scrollRemH = 0f;
                    scrollEntryTimeMs = timeMs;
                    scrollEntrySpanMm = curSpanMm;
                    scrollEntryCx = cx;
                    scrollEntryCy = cy;
                    scrollPathMm = 0f;
                    scrollPromotionLocked = false;
                    beginAction(false);
                    prevCx = cx;
                    prevCy = cy;
                    float excessMm = centDeltaMm - SCROLL_COMMIT_MM;
                    if (excessMm > 0f) {
                        float ratio = excessMm / centDeltaMm;
                        emitScroll(centDxMm * ratio, centDyMm * ratio, timeMs);
                    }
                    return;
                }

                prevCx = cx;
                prevCy = cy;
                return;
            }
            case STATE_2F_PENDING_RELEASE: {
                if (maxPointerDriftMm() > TAP_2F_MAX_MOVE_MM) {
                    twoFingerTapEligible = false;
                    enterDrain(timeMs);
                }
                return;
            }
            case STATE_2F_SCROLL: {
                if (ptrCount != 2) return;
                float cx = centroidX();
                float cy = centroidY();
                float dxMm = (cx - prevCx) * mmPerPxX;
                float dyMm = (cy - prevCy) * mmPerPxY;
                scrollPathMm += hypotf(dxMm, dyMm);

                long sinceScrollEntry = timeMs - scrollEntryTimeMs;
                if (!scrollPromotionLocked
                        && pinchMode != PINCH_MODE_OFF
                        && startSpanMm >= PINCH_MIN_START_SPAN_MM
                        && sinceScrollEntry >= 0L
                        && sinceScrollEntry <= PINCH_PROMOTE_WINDOW_MS
                        && scrollPathMm <= PINCH_PROMOTE_MAX_SCROLL_MM) {
                    float curSpanMm = spanMm(0, 1);
                    float spanDelta = Math.abs(curSpanMm - scrollEntrySpanMm);
                    float centDelta = hypotf((cx - scrollEntryCx) * mmPerPxX, (cy - scrollEntryCy) * mmPerPxY);
                    if (spanDelta >= PINCH_PROMOTE_SPAN_DELTA_MM
                            && spanDelta > centDelta * PINCH_PROMOTE_SPAN_CENTROID_RATIO) {
                        if (scrollAxesMask != 0) {
                            int mask = scrollAxesMask;
                            scrollAxesMask = 0;
                            if (sink != null) sink.onScrollStop(mask, timeMs);
                        }
                        scrollRemV = 0f;
                        scrollRemH = 0f;
                        scrollPathMm = 0f;
                        scrollPromotionLocked = false;
                        prevAngleDeg = angleDeg(0, 1);
                        prevCx = cx;
                        prevCy = cy;
                        enterPinch(curSpanMm, scrollEntrySpanMm, PINCH_PROMOTE_SPAN_DELTA_MM,
                                0f, 0f, 0f, timeMs);
                        return;
                    }
                } else if (sinceScrollEntry > PINCH_PROMOTE_WINDOW_MS
                        || scrollPathMm > PINCH_PROMOTE_MAX_SCROLL_MM) {
                    scrollPromotionLocked = true;
                }

                prevCx = cx;
                prevCy = cy;
                updateVelocity(dxMm, dyMm, timeMs);
                emitScroll(dxMm, dyMm, timeMs);
                return;
            }
            case STATE_2F_PINCH: {
                if (ptrCount != 2 || pinchBaseSpanMm < 0.1f) return;
                float cx = centroidX();
                float cy = centroidY();
                float dxLog = (cx - prevCx) * mmPerPxX * PINCH_PAN_GAIN_LOG_PX_PER_MM;
                float dyLog = (cy - prevCy) * mmPerPxY * PINCH_PAN_GAIN_LOG_PX_PER_MM;
                prevCx = cx;
                prevCy = cy;
                float curSpanMm = spanMm(0, 1);
                if (pinchActiveMode == PINCH_MODE_NATIVE) {
                    float scale = clampPinchScale(curSpanMm / pinchBaseSpanMm);
                    float angle = angleDeg(0, 1);
                    float drot = wrapAngleDeg(angle - prevAngleDeg);
                    prevAngleDeg = angle;
                    if (sink != null) sink.onPinchUpdate(dxLog, dyLog, scale, drot, timeMs);
                } else if (pinchActiveMode == PINCH_MODE_WHEEL_FALLBACK) {
                    emitPinchWheelSteps(curSpanMm, timeMs);
                }
                return;
            }
            case STATE_3F_PENDING: {
                if (ptrCount != 3) return;
                float cx = centroidX();
                float cy = centroidY();
                float stepDxMm = (cx - prevCx) * mmPerPxX;
                float stepDyMm = (cy - prevCy) * mmPerPxY;
                updateVelocity(stepDxMm, stepDyMm, timeMs);

                float maxDrift = maxPointerDriftMm();
                if (threeFingerTapEligible && maxDrift > TAP_3F_MAX_MOVE_MM) {
                    threeFingerTapEligible = false;
                }

                float centDxMm = (cx - anchorCx) * mmPerPxX;
                float centDyMm = (cy - anchorCy) * mmPerPxY;
                float centDeltaMm = hypotf(centDxMm, centDyMm);
                if (centDeltaMm >= THREE_FINGER_COMMIT_MM) {
                    threeFingerTapEligible = false;
                    clearLastSingleTap();
                    if (threeFingerMmbDrag) {
                        state = STATE_3F_MMB_DRAG;
                        resetRemainders();
                        prevCx = cx;
                        prevCy = cy;
                        beginAction(true);
                        pressButton(BTN_MIDDLE, timeMs);
                        float excessMm = centDeltaMm - THREE_FINGER_COMMIT_MM;
                        if (excessMm > 0f) {
                            float ratio = excessMm / centDeltaMm;
                            emitPointerMove(centDxMm * ratio, centDyMm * ratio, timeMs);
                        }
                    } else {
                        /* OEM 3-finger screenshot safety: silently drain with zero buttons/motion. */
                        enterDrain(timeMs);
                    }
                    return;
                }
                if (maxDrift > TAP_3F_MAX_MOVE_MM && !threeFingerMmbDrag) {
                    enterDrain(timeMs);
                    return;
                }
                prevCx = cx;
                prevCy = cy;
                return;
            }
            case STATE_3F_PENDING_RELEASE: {
                if (maxPointerDriftMm() > TAP_3F_MAX_MOVE_MM) {
                    threeFingerTapEligible = false;
                    enterDrain(timeMs);
                }
                return;
            }
            case STATE_3F_MMB_DRAG: {
                if (ptrCount != 3) return;
                float cx = centroidX();
                float cy = centroidY();
                float dxMm = (cx - prevCx) * mmPerPxX;
                float dyMm = (cy - prevCy) * mmPerPxY;
                prevCx = cx;
                prevCy = cy;
                updateVelocity(dxMm, dyMm, timeMs);
                emitPointerMove(dxMm, dyMm, timeMs);
                return;
            }
            case STATE_DRAIN:
            case STATE_IDLE:
            default:
                return;
        }
    }

    void onFingerUp(int pid, long timeMs) {
        int idx = findPointer(pid);
        if (idx < 0) return;
        float liftedDriftMm = hypotf((xs[idx] - anchorXs[idx]) * mmPerPxX, (ys[idx] - anchorYs[idx]) * mmPerPxY);
        removePointerAt(idx);
        motionDirty = false;

        switch (state) {
            case STATE_1F_PENDING: {
                if (ptrCount == 0) {
                    if (!twoFingerOnly) {
                        long dur = timeMs - gestureStartTimeMs;
                        if (tapClickEnabled && dur >= 0L && dur <= TAP_1F_MAX_DURATION_MS) {
                            emitSingleLeftTap(timeMs);
                        } else {
                            clearLastSingleTap();
                        }
                    } else {
                        clearLastSingleTap();
                    }
                    finishIdle();
                }
                return;
            }
            case STATE_1F_DRAG_PENDING: {
                if (ptrCount == 0) {
                    if (!twoFingerOnly) {
                        long dur = timeMs - gestureStartTimeMs;
                        if (tapClickEnabled && dur >= 0L && dur <= TAP_1F_MAX_DURATION_MS) {
                            /* Emit click and refresh tap window so triple-click works seamlessly. */
                            emitSingleLeftTap(timeMs);
                        } else {
                            clearLastSingleTap();
                        }
                    } else {
                        clearLastSingleTap();
                    }
                    finishIdle();
                }
                return;
            }
            case STATE_1F_MOVE: {
                if (ptrCount == 0) {
                    clearLastSingleTap();
                    finishIdle();
                } else if (pid == primaryPid) {
                    enterDrain(timeMs);
                }
                return;
            }
            case STATE_1F_DRAG: {
                if (pid == primaryPid) {
                    releaseHeldButton(timeMs);
                    endAction(false);
                    resetRemainders();
                    resetVelocity(-1L);
                    primaryPid = -1;
                    state = ptrCount > 0 ? STATE_DRAIN : STATE_IDLE;
                } else if (ptrCount == 0) {
                    releaseHeldButton(timeMs);
                    endAction(false);
                    finishIdle();
                }
                return;
            }
            case STATE_MMB_DRAG: {
                if (pid == primaryPid) {
                    finishMmbDrag(timeMs, false);
                    primaryPid = -1;
                    state = ptrCount > 0 ? STATE_DRAIN : STATE_IDLE;
                } else if (ptrCount == 0) {
                    finishMmbDrag(timeMs, false);
                    finishIdle();
                }
                return;
            }
            case STATE_2F_PENDING: {
                if (liftedDriftMm > TAP_2F_MAX_MOVE_MM) twoFingerTapEligible = false;
                if (ptrCount == 0) {
                    maybeEmitTwoFingerTap(timeMs);
                    finishIdle();
                } else {
                    state = STATE_2F_PENDING_RELEASE;
                }
                return;
            }
            case STATE_2F_PENDING_RELEASE: {
                if (liftedDriftMm > TAP_2F_MAX_MOVE_MM) twoFingerTapEligible = false;
                if (ptrCount == 0) {
                    maybeEmitTwoFingerTap(timeMs);
                    finishIdle();
                }
                return;
            }
            case STATE_2F_SCROLL: {
                finishScroll(timeMs, false);
                state = ptrCount > 0 ? STATE_DRAIN : STATE_IDLE;
                if (state == STATE_IDLE) finishIdle();
                return;
            }
            case STATE_2F_PINCH: {
                finishPinch(timeMs, false);
                state = ptrCount > 0 ? STATE_DRAIN : STATE_IDLE;
                if (state == STATE_IDLE) finishIdle();
                return;
            }
            case STATE_3F_PENDING: {
                if (liftedDriftMm > TAP_3F_MAX_MOVE_MM) threeFingerTapEligible = false;
                if (ptrCount == 0) {
                    maybeEmitThreeFingerTap(timeMs);
                    finishIdle();
                } else {
                    state = STATE_3F_PENDING_RELEASE;
                }
                return;
            }
            case STATE_3F_PENDING_RELEASE: {
                if (liftedDriftMm > TAP_3F_MAX_MOVE_MM) threeFingerTapEligible = false;
                if (ptrCount == 0) {
                    maybeEmitThreeFingerTap(timeMs);
                    finishIdle();
                }
                return;
            }
            case STATE_3F_MMB_DRAG: {
                finishMmbDrag(timeMs, false);
                state = ptrCount > 0 ? STATE_DRAIN : STATE_IDLE;
                if (state == STATE_IDLE) finishIdle();
                return;
            }
            case STATE_DRAIN: {
                if (ptrCount == 0) finishIdle();
                return;
            }
            case STATE_IDLE:
            default:
                if (ptrCount == 0) finishIdle();
                return;
        }
    }

    /** Idempotent gesture cancellation (releases held buttons/pinch/scroll with cancelled=true). */
    void cancel(long timeMs) {
        if (heldButton != 0) {
            releaseHeldButton(timeMs);
        }
        if (pinchActive) {
            pinchActive = false;
            if (sink != null) sink.onPinchEnd(true, timeMs);
        }
        pinchActiveMode = PINCH_MODE_OFF;
        pinchBaseSpanMm = 0f;
        pinchWheelPrevSpanMm = 0f;
        pinchWheelLogAccum = 0f;
        if (scrollAxesMask != 0) {
            int mask = scrollAxesMask;
            scrollAxesMask = 0;
            if (sink != null) sink.onScrollStop(mask, timeMs);
        }
        if (actionActive) {
            endAction(true);
        }
        clearLastSingleTap();
        ptrCount = 0;
        motionDirty = false;
        finishIdle();
    }

    /** Idempotent full reset (cancels active gesture and clears tap/velocity/remainder state). */
    void reset(long timeMs) {
        cancel(timeMs);
    }

    private boolean isDoubleTapDragCandidate(float xPx, float yPx, long timeMs) {
        if (!tapClickEnabled || !hasLastSingleTap) return false;
        long dt = timeMs - lastSingleTapUpMs;
        if (dt < 0L || dt > DOUBLE_TAP_WINDOW_MS) return false;
        float distMm = hypotf((xPx - lastSingleTapX) * mmPerPxX, (yPx - lastSingleTapY) * mmPerPxY);
        return distMm <= DOUBLE_TAP_MAX_DIST_MM;
    }

    private void enterTwoFingerPending(boolean tapEligible, long timeMs) {
        state = STATE_2F_PENDING;
        twoFingerTapEligible = tapEligible;
        threeFingerTapEligible = false;
        resetAnchorsToCurrent();
        anchorCx = prevCx = centroidX();
        anchorCy = prevCy = centroidY();
        startSpanMm = spanMm(0, 1);
        prevAngleDeg = angleDeg(0, 1);
        resetVelocity(timeMs);
    }

    private void enterThreeFingerPending(boolean tapEligible, long timeMs) {
        state = STATE_3F_PENDING;
        twoFingerTapEligible = false;
        threeFingerTapEligible = tapEligible;
        resetAnchorsToCurrent();
        anchorCx = prevCx = centroidX();
        anchorCy = prevCy = centroidY();
        resetVelocity(timeMs);
    }

    private void enterDrain(long timeMs) {
        twoFingerTapEligible = false;
        threeFingerTapEligible = false;
        resetRemainders();
        resetVelocity(-1L);
        state = ptrCount > 0 ? STATE_DRAIN : STATE_IDLE;
        if (state == STATE_IDLE) finishIdle();
    }

    private void enterPinch(float curSpanMm, float refSpanMm, float deadzoneMm,
            float panDxLog, float panDyLog, float drot, long timeMs) {
        state = STATE_2F_PINCH;
        pinchActiveMode = pinchMode;
        float dir = curSpanMm >= refSpanMm ? 1.0f : -1.0f;
        pinchBaseSpanMm = Math.max(1.0f, refSpanMm + dir * deadzoneMm);
        beginAction(false);
        if (pinchActiveMode == PINCH_MODE_NATIVE) {
            pinchActive = true;
            if (sink != null) sink.onPinchBegin(timeMs);
            float scale = clampPinchScale(curSpanMm / pinchBaseSpanMm);
            if (sink != null) sink.onPinchUpdate(panDxLog, panDyLog, scale, drot, timeMs);
        } else if (pinchActiveMode == PINCH_MODE_WHEEL_FALLBACK) {
            pinchActive = false;
            pinchWheelPrevSpanMm = pinchBaseSpanMm;
            pinchWheelLogAccum = 0f;
            emitPinchWheelSteps(curSpanMm, timeMs);
        }
    }

    private void emitPinchWheelSteps(float curSpanMm, long timeMs) {
        if (!Float.isFinite(curSpanMm) || curSpanMm < 1.0f) return;
        double dlog = Math.log((double) curSpanMm / (double) Math.max(1.0f, pinchWheelPrevSpanMm));
        if (Double.isFinite(dlog)) {
            pinchWheelLogAccum += (float) dlog;
            pinchWheelPrevSpanMm = curSpanMm;
        }
        if (!Float.isFinite(pinchWheelLogAccum)) {
            pinchWheelLogAccum = 0f;
            return;
        }
        int rawSteps = -(int) (pinchWheelLogAccum / PINCH_WHEEL_STEP_LOG);
        if (rawSteps != 0) {
            int steps = Math.max(-PINCH_WHEEL_MAX_STEPS_PER_FRAME,
                    Math.min(PINCH_WHEEL_MAX_STEPS_PER_FRAME, rawSteps));
            pinchWheelLogAccum += steps * PINCH_WHEEL_STEP_LOG;
            if (sink != null) sink.onPinchWheelSteps(steps, timeMs);
        }
    }

    private void finishScroll(long timeMs, boolean cancelled) {
        if (scrollAxesMask != 0) {
            int mask = scrollAxesMask;
            scrollAxesMask = 0;
            if (sink != null) sink.onScrollStop(mask, timeMs);
        }
        scrollPathMm = 0f;
        scrollPromotionLocked = false;
        endAction(cancelled);
        resetRemainders();
        resetVelocity(-1L);
    }

    private void finishPinch(long timeMs, boolean cancelled) {
        if (pinchActive) {
            pinchActive = false;
            if (sink != null) sink.onPinchEnd(cancelled, timeMs);
        }
        pinchActiveMode = PINCH_MODE_OFF;
        pinchBaseSpanMm = 0f;
        pinchWheelPrevSpanMm = 0f;
        pinchWheelLogAccum = 0f;
        endAction(cancelled);
        resetRemainders();
        resetVelocity(-1L);
    }

    private void finishMmbDrag(long timeMs, boolean cancelled) {
        releaseHeldButton(timeMs);
        endAction(cancelled);
        resetRemainders();
        resetVelocity(-1L);
    }

    private void finishIdle() {
        state = STATE_IDLE;
        primaryPid = -1;
        motionDirty = false;
        twoFingerTapEligible = false;
        threeFingerTapEligible = false;
        pinchActiveMode = PINCH_MODE_OFF;
        pinchBaseSpanMm = 0f;
        pinchWheelPrevSpanMm = 0f;
        pinchWheelLogAccum = 0f;
        scrollEntryTimeMs = 0L;
        scrollEntrySpanMm = 0f;
        scrollEntryCx = 0f;
        scrollEntryCy = 0f;
        scrollPathMm = 0f;
        scrollPromotionLocked = false;
        resetRemainders();
        resetVelocity(-1L);
    }

    private void clearLastSingleTap() {
        hasLastSingleTap = false;
        lastSingleTapUpMs = 0L;
        lastSingleTapX = 0f;
        lastSingleTapY = 0f;
    }

    private void emitSingleLeftTap(long timeMs) {
        beginAction(false);
        if (sink != null) {
            sink.onButton(BTN_LEFT, true, timeMs);
            sink.onButton(BTN_LEFT, false, timeMs);
        }
        endAction(false);
        hasLastSingleTap = true;
        lastSingleTapUpMs = timeMs;
        lastSingleTapX = primaryDownX;
        lastSingleTapY = primaryDownY;
        if (sink != null) sink.onSingleLeftTapCompleted(timeMs);
    }

    private void maybeEmitTwoFingerTap(long timeMs) {
        long dur = timeMs - gestureStartTimeMs;
        clearLastSingleTap();
        if (!twoFingerOnly && tapClickEnabled && twoFingerTapEligible && dur >= 0L && dur <= TAP_2F_MAX_DURATION_MS) {
            beginAction(false);
            if (sink != null) {
                sink.onButton(BTN_RIGHT, true, timeMs);
                sink.onButton(BTN_RIGHT, false, timeMs);
            }
            endAction(false);
        }
    }

    private void maybeEmitThreeFingerTap(long timeMs) {
        long dur = timeMs - gestureStartTimeMs;
        clearLastSingleTap();
        if (!twoFingerOnly && tapClickEnabled && threeFingerTapEligible && dur >= 0L && dur <= TAP_3F_MAX_DURATION_MS) {
            beginAction(false);
            if (sink != null) {
                sink.onButton(BTN_MIDDLE, true, timeMs);
                sink.onButton(BTN_MIDDLE, false, timeMs);
            }
            endAction(false);
        }
    }

    private void beginAction(boolean isMmb) {
        if (!actionActive) {
            actionActive = true;
            actionIsMmb = isMmb;
            if (sink != null) sink.onActionStarted(isMmb);
        }
    }

    private void endAction(boolean cancelled) {
        if (actionActive) {
            boolean wasMmb = actionIsMmb;
            actionActive = false;
            actionIsMmb = false;
            if (sink != null) sink.onActionEnded(wasMmb, cancelled);
        }
    }

    private void pressButton(int button, long timeMs) {
        if (heldButton == button) return;
        if (heldButton != 0) releaseHeldButton(timeMs);
        heldButton = button;
        if (sink != null) sink.onButton(button, true, timeMs);
    }

    private void releaseHeldButton(long timeMs) {
        if (heldButton == 0) return;
        int btn = heldButton;
        heldButton = 0;
        if (sink != null) sink.onButton(btn, false, timeMs);
    }

    private void resetVelocity(long timeMs) {
        emaVelMmPerSec = 0f;
        lastVelTimeMs = timeMs;
    }

    private void resetRemainders() {
        ptrRemX = 0f;
        ptrRemY = 0f;
        scrollRemV = 0f;
        scrollRemH = 0f;
    }

    private void updateVelocity(float dxMm, float dyMm, long timeMs) {
        if (lastVelTimeMs < 0L) {
            emaVelMmPerSec = 0f;
            lastVelTimeMs = timeMs;
            return;
        }
        long dtMs = timeMs - lastVelTimeMs;
        if (dtMs > VEL_PAUSE_RESET_MS) {
            emaVelMmPerSec = 0f;
            lastVelTimeMs = timeMs;
            return;
        }
        if (dtMs <= 0L) {
            if (!Float.isFinite(emaVelMmPerSec) || emaVelMmPerSec < 0f) emaVelMmPerSec = 0f;
            return;
        }
        float distMm = hypotf(dxMm, dyMm);
        float instSpeed = distMm / (dtMs * 0.001f);
        if (!Float.isFinite(instSpeed) || instSpeed < 0f) instSpeed = 0f;
        float alpha = (float) (1.0 - Math.exp(-dtMs / (double) VEL_EMA_TAU_MS));
        float next = emaVelMmPerSec + alpha * (instSpeed - emaVelMmPerSec);
        emaVelMmPerSec = (Float.isFinite(next) && next >= 0f) ? next : 0f;
        lastVelTimeMs = timeMs;
    }

    private void emitPointerMove(float dxMm, float dyMm, long timeMs) {
        if (dxMm == 0f && dyMm == 0f) return;
        float gain = pointerGainLogPxPerMm(emaVelMmPerSec) * sensitivity;
        float rawDx = dxMm * gain;
        float rawDy = dyMm * gain;
        if (!Float.isFinite(rawDx)) rawDx = 0f;
        if (!Float.isFinite(rawDy)) rawDy = 0f;

        float totalX = ptrRemX + rawDx;
        float totalY = ptrRemY + rawDy;
        float emitX = quantizeTowardZero(totalX);
        float emitY = quantizeTowardZero(totalY);
        ptrRemX = totalX - emitX;
        ptrRemY = totalY - emitY;
        if ((emitX != 0f || emitY != 0f) && sink != null) {
            sink.onMoveDelta(emitX, emitY, timeMs);
        }
    }

    private void emitScroll(float dxMm, float dyMm, long timeMs) {
        if (dxMm == 0f && dyMm == 0f) return;
        /* Soft cross-axis noise gate: eliminates tiny unintended drift while keeping diagonal pans smooth. */
        float ax = Math.abs(dxMm);
        float ay = Math.abs(dyMm);
        if (ay > ax && ay > 0f) {
            float r = ax / ay;
            if (r <= SCROLL_CROSS_GATE_LO) dxMm = 0f;
            else if (r < SCROLL_CROSS_GATE_HI) {
                dxMm *= (r - SCROLL_CROSS_GATE_LO) / (SCROLL_CROSS_GATE_HI - SCROLL_CROSS_GATE_LO);
            }
        } else if (ax > ay && ax > 0f) {
            float r = ay / ax;
            if (r <= SCROLL_CROSS_GATE_LO) dyMm = 0f;
            else if (r < SCROLL_CROSS_GATE_HI) {
                dyMm *= (r - SCROLL_CROSS_GATE_LO) / (SCROLL_CROSS_GATE_HI - SCROLL_CROSS_GATE_LO);
            }
        }

        float gain = scrollGainLogPxPerMm(emaVelMmPerSec);
        float sign = naturalScroll ? -1.0f : 1.0f;
        float rawV = sign * dyMm * gain;
        float rawH = sign * dxMm * gain;
        if (!Float.isFinite(rawV)) rawV = 0f;
        if (!Float.isFinite(rawH)) rawH = 0f;

        float totalV = scrollRemV + rawV;
        float totalH = scrollRemH + rawH;
        float emitV = quantizeTowardZero(totalV);
        float emitH = quantizeTowardZero(totalH);
        scrollRemV = totalV - emitV;
        scrollRemH = totalH - emitH;
        if (emitV != 0f) scrollAxesMask |= 1;
        if (emitH != 0f) scrollAxesMask |= 2;
        if ((emitV != 0f || emitH != 0f) && sink != null) {
            sink.onScroll(emitV, emitH, timeMs);
        }
    }

    private static float quantizeTowardZero(float val) {
        if (!Float.isFinite(val)) return 0f;
        double scaled = val * (double) INV_QUANTUM;
        if (scaled > 1e7 || scaled < -1e7) {
            return (float) (Math.rint(scaled) * (double) QUANTUM_LOG_PX);
        }
        int q = (int) scaled;
        return q * QUANTUM_LOG_PX;
    }

    private int findPointer(int pid) {
        for (int i = 0; i < ptrCount; i++) {
            if (pids[i] == pid) return i;
        }
        return -1;
    }

    private void removePointerAt(int idx) {
        for (int j = idx + 1; j < ptrCount; j++) {
            pids[j - 1] = pids[j];
            xs[j - 1] = xs[j];
            ys[j - 1] = ys[j];
            anchorXs[j - 1] = anchorXs[j];
            anchorYs[j - 1] = anchorYs[j];
        }
        ptrCount--;
    }

    private void resetAnchorsToCurrent() {
        for (int i = 0; i < ptrCount; i++) {
            anchorXs[i] = xs[i];
            anchorYs[i] = ys[i];
        }
    }

    private float maxPointerDriftMm() {
        float max = 0f;
        for (int i = 0; i < ptrCount; i++) {
            float d = hypotf((xs[i] - anchorXs[i]) * mmPerPxX, (ys[i] - anchorYs[i]) * mmPerPxY);
            if (d > max) max = d;
        }
        return max;
    }

    private float centroidX() {
        if (ptrCount <= 0) return 0f;
        float sum = 0f;
        for (int i = 0; i < ptrCount; i++) sum += xs[i];
        return sum / ptrCount;
    }

    private float centroidY() {
        if (ptrCount <= 0) return 0f;
        float sum = 0f;
        for (int i = 0; i < ptrCount; i++) sum += ys[i];
        return sum / ptrCount;
    }

    private float spanMm(int i, int j) {
        if (i < 0 || j < 0 || i >= ptrCount || j >= ptrCount) return 0f;
        return hypotf((xs[j] - xs[i]) * mmPerPxX, (ys[j] - ys[i]) * mmPerPxY);
    }

    private float angleDeg(int i, int j) {
        if (i < 0 || j < 0 || i >= ptrCount || j >= ptrCount) return 0f;
        return (float) Math.toDegrees(Math.atan2((ys[j] - ys[i]) * mmPerPxY, (xs[j] - xs[i]) * mmPerPxX));
    }

    private static float hypotf(float a, float b) {
        return (float) Math.hypot(a, b);
    }
}
