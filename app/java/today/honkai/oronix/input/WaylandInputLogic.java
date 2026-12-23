package today.honkai.oronix.input;

/**
 * Pure-JVM Activity-wide multi-pointer stylus and palm-rejection state machine shared across
 * main canvas (popupId = 0), all xdg_popup surfaces (popupId > 0), and letterbox background.
 * Zero android.* imports so it runs directly under host JVM tests.
 */
final class WaylandInputLogic {
    /* MotionEvent action constants (matching Android MotionEvent values). */
    static final int ACTION_DOWN = 0;
    static final int ACTION_UP = 1;
    static final int ACTION_MOVE = 2;
    static final int ACTION_CANCEL = 3;
    static final int ACTION_POINTER_DOWN = 5;
    static final int ACTION_POINTER_UP = 6;
    static final int ACTION_HOVER_MOVE = 7;
    static final int ACTION_HOVER_ENTER = 9;
    static final int ACTION_HOVER_EXIT = 10;
    static final int ACTION_BUTTON_PRESS = 11;
    static final int ACTION_BUTTON_RELEASE = 12;

    /* Tool type constants (matching Android MotionEvent values; TOOL_TYPE_PALM_RAW=5 is raw kernel/OEM). */
    static final int TOOL_TYPE_UNKNOWN = 0;
    static final int TOOL_TYPE_FINGER = 1;
    static final int TOOL_TYPE_STYLUS = 2;
    static final int TOOL_TYPE_MOUSE = 3;
    static final int TOOL_TYPE_ERASER = 4;
    static final int TOOL_TYPE_PALM_RAW = 5;

    /* Stylus tool kinds for Wayland zwp_tablet_v2. */
    static final int STYLUS_TOOL_PEN = 0;
    static final int STYLUS_TOOL_ERASER = 1;

    static final int MAX_TOUCH_PTS = 16;
    static final long DEFAULT_PALM_COOLDOWN_MS = 300L;
    static final long HOVER_CANCEL_PALM_WINDOW_MS = 250L;

    interface Sink {
        void onTouchDown(int popupId, long timeMs, int pid, float x, float y);
        void onTouchMotion(int popupId, long timeMs, int pid, float x, float y);
        void onTouchUp(int popupId, long timeMs, int pid);
        void onTouchFrame(int popupId, long timeMs);
        void onTouchCancel(int popupId, long timeMs);

        void onStylusDown(int popupId, long timeMs, int stylusIdx, int toolKind, float x, float y);
        void onStylusMove(int popupId, long timeMs, int stylusIdx, int toolKind, float x, float y);
        void onStylusUp(int popupId, long timeMs, int stylusIdx, int toolKind, float x, float y);
        void onStylusCancel(int popupId, long timeMs);
        void onStylusHover(int popupId, int prevPopupId, long timeMs, int stylusIdx, int toolKind, float x, float y);
        void onStylusHoverExit(int popupId, long timeMs);
        void onStylusButton(int popupId, int prevPopupId, long timeMs, int stylusIdx, int toolKind, boolean tipDown, float x, float y);
    }

    static final class HeldTouch {
        int pid;
        int popupId;
        float x;
        float y;
        long downTimeMs;
    }

    private int stylusPointerId = -1;
    private boolean stylusDown = false;
    private boolean stylusHovering = false;
    private int stylusPopupId = 0;
    private int lockedStylusToolKind = STYLUS_TOOL_PEN;
    private long lastStylusActiveMs = 0L;
    private long palmCooldownMs = DEFAULT_PALM_COOLDOWN_MS;

    private final int[] activeGuestTouchIds = new int[MAX_TOUCH_PTS];
    private int activeGuestTouchCount = 0;
    private int activeTouchPopup = 0;
    private long firstTouchDownMs = 0L;

    private int[] suppressedPointerIds = new int[MAX_TOUCH_PTS * 2];
    private int suppressedCount = 0;

    private final HeldTouch cooldownHeldTouch = new HeldTouch();
    private boolean hasCooldownHeldTouch = false;

    WaylandInputLogic() {}

    WaylandInputLogic(long palmCooldownMs) {
        this.palmCooldownMs = Math.max(0L, palmCooldownMs);
    }

    static boolean isStylusToolType(int toolType) {
        return toolType == TOOL_TYPE_STYLUS || toolType == TOOL_TYPE_ERASER;
    }

    static boolean isPalmToolType(int toolType) {
        return toolType == TOOL_TYPE_PALM_RAW;
    }

    static int resolveToolKind(int toolType, boolean eraserToggle) {
        return (toolType == TOOL_TYPE_ERASER || eraserToggle) ? STYLUS_TOOL_ERASER : STYLUS_TOOL_PEN;
    }

    int stylusPointerId() { return stylusPointerId; }
    boolean isStylusDown() { return stylusDown; }
    boolean isStylusHovering() { return stylusHovering; }
    int stylusPopupId() { return stylusPopupId; }
    int lockedStylusToolKind() { return lockedStylusToolKind; }
    long lastStylusActiveMs() { return lastStylusActiveMs; }
    long palmCooldownMs() { return palmCooldownMs; }
    int activeGuestTouchCount() { return activeGuestTouchCount; }
    int activeTouchPopup() { return activeTouchPopup; }
    long firstTouchDownMs() { return firstTouchDownMs; }
    boolean hasCooldownHeldTouch() { return hasCooldownHeldTouch; }
    int suppressedCount() { return suppressedCount; }

    void setPalmCooldownMs(long ms) {
        this.palmCooldownMs = Math.max(0L, ms);
    }

    boolean isInPalmCooldown(long nowMs) {
        return !stylusDown && !stylusHovering
            && lastStylusActiveMs > 0L
            && (nowMs - lastStylusActiveMs) < palmCooldownMs;
    }

    /**
     * Returns true if a letterbox touch on root should NOT dismiss popups because the stylus is
     * currently active, hovering, or within the post-pen palm cooldown window.
     */
    boolean shouldSuppressLetterboxTouch(long nowMs, boolean isStylus, boolean isMouse) {
        if (isStylus || isMouse) return false;
        return stylusDown || stylusHovering || isInPalmCooldown(nowMs);
    }

    boolean isActiveGuestTouch(int pid) {
        for (int i = 0; i < activeGuestTouchCount; i++) {
            if (activeGuestTouchIds[i] == pid) return true;
        }
        return false;
    }

    boolean isSuppressed(int pid) {
        for (int i = 0; i < suppressedCount; i++) {
            if (suppressedPointerIds[i] == pid) return true;
        }
        return false;
    }

    private boolean addActiveGuestTouch(int pid) {
        if (isActiveGuestTouch(pid)) return false;
        if (activeGuestTouchCount >= MAX_TOUCH_PTS) return false;
        activeGuestTouchIds[activeGuestTouchCount++] = pid;
        return true;
    }

    private boolean removeActiveGuestTouch(int pid) {
        for (int i = 0; i < activeGuestTouchCount; i++) {
            if (activeGuestTouchIds[i] == pid) {
                for (int j = i + 1; j < activeGuestTouchCount; j++) {
                    activeGuestTouchIds[j - 1] = activeGuestTouchIds[j];
                }
                activeGuestTouchCount--;
                return true;
            }
        }
        return false;
    }

    private void addSuppressed(int pid) {
        if (isSuppressed(pid)) return;
        if (suppressedCount >= suppressedPointerIds.length) {
            int[] next = new int[suppressedPointerIds.length * 2];
            System.arraycopy(suppressedPointerIds, 0, next, 0, suppressedCount);
            suppressedPointerIds = next;
        }
        suppressedPointerIds[suppressedCount++] = pid;
    }

    private void removeSuppressed(int pid) {
        for (int i = 0; i < suppressedCount; i++) {
            if (suppressedPointerIds[i] == pid) {
                suppressedPointerIds[i] = suppressedPointerIds[--suppressedCount];
                return;
            }
        }
    }

    private void suppressAllExcept(int pointerCount, int[] pointerIds, int skipIdx) {
        for (int i = 0; i < pointerCount; i++) {
            if (i != skipIdx) addSuppressed(pointerIds[i]);
        }
    }

    private void removeAllSuppressed(int pointerCount, int[] pointerIds, int skipIdx) {
        for (int i = 0; i < pointerCount; i++) {
            if (i != skipIdx) removeSuppressed(pointerIds[i]);
        }
    }

    private void cancelActiveTouchesToSuppressed(long nowMs, Sink sink) {
        if (activeGuestTouchCount > 0) {
            int cancelPopup = activeTouchPopup;
            for (int i = 0; i < activeGuestTouchCount; i++) {
                addSuppressed(activeGuestTouchIds[i]);
            }
            activeGuestTouchCount = 0;
            sink.onTouchCancel(cancelPopup, nowMs);
        }
        if (hasCooldownHeldTouch) {
            addSuppressed(cooldownHeldTouch.pid);
            hasCooldownHeldTouch = false;
        }
    }

    int findStylusIndex(int pointerCount, int[] pointerIds, int[] toolTypes, boolean fromStylusSource) {
        if (pointerCount <= 0) return -1;
        if (stylusDown && stylusPointerId >= 0) {
            for (int i = 0; i < pointerCount; i++) {
                if (pointerIds[i] == stylusPointerId && isStylusToolType(toolTypes[i])) {
                    return i;
                }
            }
        }
        for (int i = 0; i < pointerCount; i++) {
            if (isStylusToolType(toolTypes[i])) {
                return i;
            }
        }
        /* OEM fallback: stylus stream cancel/exit with toolType cleared to UNKNOWN while SOURCE_STYLUS is preserved. */
        if (fromStylusSource && (stylusDown || stylusHovering)) {
            if (stylusDown && stylusPointerId >= 0) {
                for (int i = 0; i < pointerCount; i++) {
                    if (pointerIds[i] == stylusPointerId && toolTypes[i] == TOOL_TYPE_UNKNOWN) {
                        return i;
                    }
                }
            } else if (toolTypes[0] == TOOL_TYPE_UNKNOWN) {
                return 0;
            }
        }
        return -1;
    }

    /**
     * Processes a touch or stylus touch MotionEvent.
     */
    void onTouchEvent(int popupId, int action, int actionIdx, long nowMs,
                      int pointerCount, int[] pointerIds, int[] toolTypes,
                      float[] xs, float[] ys, boolean canceled,
                      boolean fromStylusSource, boolean eraserToggle, Sink sink) {
        if (pointerCount <= 0 || sink == null) return;
        if (actionIdx < 0 || actionIdx >= pointerCount) actionIdx = 0;

        int stylusIdx = findStylusIndex(pointerCount, pointerIds, toolTypes, fromStylusSource);
        if (stylusIdx >= 0) {
            handleStylusTouchEvent(popupId, action, actionIdx, stylusIdx, nowMs,
                pointerCount, pointerIds, toolTypes, xs, ys, canceled, eraserToggle, sink);
            return;
        }

        /* Independent touchscreen stream while stylus tip is down: suppress without disturbing stylus. */
        if (stylusDown) {
            handleSuppressedTouchStream(action, actionIdx, pointerCount, pointerIds);
            return;
        }

        handleFingerTouchEvent(popupId, action, actionIdx, nowMs,
            pointerCount, pointerIds, toolTypes, xs, ys, canceled, sink);
    }

    private void handleStylusTouchEvent(int popupId, int action, int actionIdx, int stylusIdx, long nowMs,
                                        int pointerCount, int[] pointerIds, int[] toolTypes,
                                        float[] xs, float[] ys, boolean canceled, boolean eraserToggle, Sink sink) {
        int spid = pointerIds[stylusIdx];
        float sx = xs[stylusIdx];
        float sy = ys[stylusIdx];

        if (action == ACTION_DOWN || (action == ACTION_POINTER_DOWN && actionIdx == stylusIdx)) {
            if (stylusDown) {
                int oldPopup = stylusPopupId;
                stylusDown = false;
                stylusPointerId = -1;
                sink.onStylusCancel(oldPopup, nowMs);
            }
            cancelActiveTouchesToSuppressed(nowMs, sink);
            suppressAllExcept(pointerCount, pointerIds, stylusIdx);
            stylusDown = true;
            stylusPointerId = spid;
            stylusHovering = false;
            stylusPopupId = popupId;
            lockedStylusToolKind = resolveToolKind(toolTypes[stylusIdx], eraserToggle);
            lastStylusActiveMs = nowMs;
            sink.onStylusDown(popupId, nowMs, stylusIdx, lockedStylusToolKind, sx, sy);
            return;
        }

        if (action == ACTION_POINTER_DOWN) {
            /* Non-stylus pointer (palm) joining while stylus is present. */
            suppressAllExcept(pointerCount, pointerIds, stylusIdx);
            if (stylusDown) lastStylusActiveMs = nowMs;
            return;
        }

        if (action == ACTION_MOVE) {
            suppressAllExcept(pointerCount, pointerIds, stylusIdx);
            if (stylusDown && spid == stylusPointerId) {
                lastStylusActiveMs = nowMs;
                sink.onStylusMove(stylusPopupId, nowMs, stylusIdx, lockedStylusToolKind, sx, sy);
            }
            return;
        }

        if (action == ACTION_UP || (action == ACTION_POINTER_UP && actionIdx == stylusIdx)) {
            suppressAllExcept(pointerCount, pointerIds, stylusIdx);
            if (stylusDown && spid == stylusPointerId) {
                int liftPopup = stylusPopupId;
                int liftTool = lockedStylusToolKind;
                stylusDown = false;
                stylusPointerId = -1;
                lastStylusActiveMs = nowMs;
                if (canceled) {
                    sink.onStylusCancel(liftPopup, nowMs);
                } else {
                    sink.onStylusUp(liftPopup, nowMs, stylusIdx, liftTool, sx, sy);
                }
            }
            return;
        }

        if (action == ACTION_POINTER_UP) {
            /* Non-stylus palm lifted while stylus remains down. */
            removeSuppressed(pointerIds[actionIdx]);
            if (stylusDown) lastStylusActiveMs = nowMs;
            return;
        }

        if (action == ACTION_CANCEL) {
            removeAllSuppressed(pointerCount, pointerIds, stylusIdx);
            if (stylusDown) {
                int cancelPopup = stylusPopupId;
                stylusDown = false;
                stylusPointerId = -1;
                stylusHovering = false;
                lastStylusActiveMs = nowMs;
                sink.onStylusCancel(cancelPopup, nowMs);
            }
        }
    }

    private void handleSuppressedTouchStream(int action, int actionIdx, int pointerCount, int[] pointerIds) {
        switch (action) {
            case ACTION_DOWN:
            case ACTION_MOVE:
                suppressAllExcept(pointerCount, pointerIds, -1);
                break;
            case ACTION_POINTER_DOWN:
                addSuppressed(pointerIds[actionIdx]);
                break;
            case ACTION_POINTER_UP:
                removeSuppressed(pointerIds[actionIdx]);
                break;
            case ACTION_UP:
            case ACTION_CANCEL:
                removeAllSuppressed(pointerCount, pointerIds, -1);
                break;
            default:
                break;
        }
    }

    private void handleFingerTouchEvent(int popupId, int action, int actionIdx, long nowMs,
                                        int pointerCount, int[] pointerIds, int[] toolTypes,
                                        float[] xs, float[] ys, boolean canceled, Sink sink) {
        int apid = pointerIds[actionIdx];
        int atool = toolTypes[actionIdx];
        float ax = xs[actionIdx];
        float ay = ys[actionIdx];

        switch (action) {
            case ACTION_DOWN: {
                removeSuppressed(apid);
                if (hasCooldownHeldTouch && cooldownHeldTouch.popupId == popupId) {
                    hasCooldownHeldTouch = false;
                }
                if (activeGuestTouchCount > 0 && activeTouchPopup == popupId) {
                    activeGuestTouchCount = 0;
                    sink.onTouchCancel(popupId, nowMs);
                }
                if (isPalmToolType(atool) || canceled || stylusHovering) {
                    addSuppressed(apid);
                    return;
                }
                if (isInPalmCooldown(nowMs)) {
                    cooldownHeldTouch.pid = apid;
                    cooldownHeldTouch.popupId = popupId;
                    cooldownHeldTouch.x = ax;
                    cooldownHeldTouch.y = ay;
                    cooldownHeldTouch.downTimeMs = nowMs;
                    hasCooldownHeldTouch = true;
                    return;
                }
                if (activeGuestTouchCount > 0 && activeTouchPopup != popupId) {
                    int oldPopup = activeTouchPopup;
                    activeGuestTouchCount = 0;
                    sink.onTouchCancel(oldPopup, nowMs);
                }
                if (addActiveGuestTouch(apid)) {
                    activeTouchPopup = popupId;
                    firstTouchDownMs = nowMs;
                    sink.onTouchDown(popupId, nowMs, apid, ax, ay);
                    sink.onTouchFrame(popupId, nowMs);
                }
                return;
            }
            case ACTION_POINTER_DOWN: {
                removeSuppressed(apid);
                if (isPalmToolType(atool) || canceled || stylusHovering) {
                    addSuppressed(apid);
                    return;
                }
                if (hasCooldownHeldTouch && cooldownHeldTouch.popupId == popupId && cooldownHeldTouch.pid != apid) {
                    boolean heldIsPalm = false;
                    float hx = cooldownHeldTouch.x;
                    float hy = cooldownHeldTouch.y;
                    for (int i = 0; i < pointerCount; i++) {
                        if (pointerIds[i] == cooldownHeldTouch.pid) {
                            if (isPalmToolType(toolTypes[i])) {
                                heldIsPalm = true;
                            } else {
                                hx = xs[i];
                                hy = ys[i];
                            }
                            break;
                        }
                    }
                    if (heldIsPalm) {
                        addSuppressed(cooldownHeldTouch.pid);
                        hasCooldownHeldTouch = false;
                    } else {
                        /* 2nd valid non-canceled finger breaks out of cooldown for intentional 2-finger pinch. */
                        int pid1 = cooldownHeldTouch.pid;
                        long down1 = cooldownHeldTouch.downTimeMs;
                        hasCooldownHeldTouch = false;
                        lastStylusActiveMs = 0L;
                        if (activeGuestTouchCount > 0 && activeTouchPopup != popupId) {
                            int oldPopup = activeTouchPopup;
                            activeGuestTouchCount = 0;
                            sink.onTouchCancel(oldPopup, nowMs);
                        }
                        boolean added1 = addActiveGuestTouch(pid1);
                        boolean added2 = addActiveGuestTouch(apid);
                        if (added1 || added2) {
                            activeTouchPopup = popupId;
                            firstTouchDownMs = down1;
                            if (added1) sink.onTouchDown(popupId, nowMs, pid1, hx, hy);
                            if (added2) sink.onTouchDown(popupId, nowMs, apid, ax, ay);
                            sink.onTouchFrame(popupId, nowMs);
                        }
                        return;
                    }
                }
                if (isInPalmCooldown(nowMs)) {
                    cooldownHeldTouch.pid = apid;
                    cooldownHeldTouch.popupId = popupId;
                    cooldownHeldTouch.x = ax;
                    cooldownHeldTouch.y = ay;
                    cooldownHeldTouch.downTimeMs = nowMs;
                    hasCooldownHeldTouch = true;
                    return;
                }
                if (activeGuestTouchCount == 0) {
                    activeTouchPopup = popupId;
                    firstTouchDownMs = nowMs;
                } else if (activeTouchPopup != popupId) {
                    int oldPopup = activeTouchPopup;
                    activeGuestTouchCount = 0;
                    sink.onTouchCancel(oldPopup, nowMs);
                    activeTouchPopup = popupId;
                    firstTouchDownMs = nowMs;
                }
                if (addActiveGuestTouch(apid)) {
                    sink.onTouchDown(popupId, nowMs, apid, ax, ay);
                    sink.onTouchFrame(popupId, nowMs);
                }
                return;
            }
            case ACTION_MOVE: {
                if (hasCooldownHeldTouch && cooldownHeldTouch.popupId == popupId) {
                    for (int i = 0; i < pointerCount; i++) {
                        if (pointerIds[i] == cooldownHeldTouch.pid) {
                            if (isPalmToolType(toolTypes[i])) {
                                addSuppressed(cooldownHeldTouch.pid);
                                hasCooldownHeldTouch = false;
                            } else {
                                cooldownHeldTouch.x = xs[i];
                                cooldownHeldTouch.y = ys[i];
                            }
                            break;
                        }
                    }
                }
                if (activeGuestTouchCount <= 0 || activeTouchPopup != popupId) return;
                boolean emitted = false;
                for (int i = 0; i < pointerCount; i++) {
                    int pid = pointerIds[i];
                    if (!isActiveGuestTouch(pid)) continue;
                    if (isPalmToolType(toolTypes[i])) {
                        addSuppressed(pid);
                        if (activeGuestTouchCount == 1) {
                            activeGuestTouchCount = 0;
                            sink.onTouchCancel(popupId, nowMs);
                            return;
                        }
                        removeActiveGuestTouch(pid);
                        sink.onTouchUp(popupId, nowMs, pid);
                        emitted = true;
                        continue;
                    }
                    sink.onTouchMotion(popupId, nowMs, pid, xs[i], ys[i]);
                    emitted = true;
                }
                if (emitted) sink.onTouchFrame(popupId, nowMs);
                return;
            }
            case ACTION_POINTER_UP: {
                if (isSuppressed(apid)) {
                    removeSuppressed(apid);
                    return;
                }
                if (hasCooldownHeldTouch && cooldownHeldTouch.pid == apid && cooldownHeldTouch.popupId == popupId) {
                    hasCooldownHeldTouch = false;
                    return;
                }
                if (activeTouchPopup != popupId || !isActiveGuestTouch(apid)) return;
                int touchPopup = activeTouchPopup;
                if (canceled && activeGuestTouchCount == 1) {
                    /* Sole active pointer canceled by OS palm rejection: emit cancel, never phantom click up. */
                    activeGuestTouchCount = 0;
                    sink.onTouchCancel(touchPopup, nowMs);
                    return;
                }
                removeActiveGuestTouch(apid);
                sink.onTouchUp(touchPopup, nowMs, apid);
                sink.onTouchFrame(touchPopup, nowMs);
                return;
            }
            case ACTION_UP: {
                if (isSuppressed(apid)) {
                    removeAllSuppressed(pointerCount, pointerIds, -1);
                    if (hasCooldownHeldTouch && cooldownHeldTouch.popupId == popupId) {
                        hasCooldownHeldTouch = false;
                    }
                    return;
                }
                if (hasCooldownHeldTouch && cooldownHeldTouch.pid == apid && cooldownHeldTouch.popupId == popupId) {
                    hasCooldownHeldTouch = false;
                    removeAllSuppressed(pointerCount, pointerIds, -1);
                    return;
                }
                removeAllSuppressed(pointerCount, pointerIds, -1);
                if (activeTouchPopup != popupId || !isActiveGuestTouch(apid)) {
                    if (hasCooldownHeldTouch && cooldownHeldTouch.popupId == popupId) {
                        hasCooldownHeldTouch = false;
                    }
                    return;
                }
                int touchPopup = activeTouchPopup;
                if (canceled) {
                    activeGuestTouchCount = 0;
                    sink.onTouchCancel(touchPopup, nowMs);
                    return;
                }
                removeActiveGuestTouch(apid);
                sink.onTouchUp(touchPopup, nowMs, apid);
                sink.onTouchFrame(touchPopup, nowMs);
                if (activeGuestTouchCount > 0 && activeTouchPopup == popupId) {
                    activeGuestTouchCount = 0;
                }
                return;
            }
            case ACTION_CANCEL: {
                removeAllSuppressed(pointerCount, pointerIds, -1);
                if (hasCooldownHeldTouch && cooldownHeldTouch.popupId == popupId) {
                    hasCooldownHeldTouch = false;
                }
                if (activeGuestTouchCount > 0 && activeTouchPopup == popupId) {
                    int cancelPopup = activeTouchPopup;
                    activeGuestTouchCount = 0;
                    sink.onTouchCancel(cancelPopup, nowMs);
                }
                return;
            }
            default:
                return;
        }
    }

    /**
     * Processes stylus hover and barrel-button generic motion events.
     * Returns true if handled as a stylus event.
     */
    boolean onStylusGenericMotion(int popupId, int action, long nowMs,
                                  int pointerCount, int[] pointerIds, int[] toolTypes,
                                  float[] xs, float[] ys, boolean fromStylusSource,
                                  boolean eraserToggle, Sink sink) {
        return onStylusGenericMotion(popupId, action, nowMs, pointerCount, pointerIds, toolTypes,
            xs, ys, fromStylusSource, eraserToggle, false, sink);
    }

    /**
     * Processes stylus hover and barrel-button generic motion events.
     * When {@code forceCancelSingleTouch} is true, any single active guest touch is canceled and
     * suppressed on hover enter regardless of age (e.g. an unengaged resting palm in trackpad
     * pending state or pen-only mode), while active multi-finger gestures remain uninterrupted.
     */
    boolean onStylusGenericMotion(int popupId, int action, long nowMs,
                                  int pointerCount, int[] pointerIds, int[] toolTypes,
                                  float[] xs, float[] ys, boolean fromStylusSource,
                                  boolean eraserToggle, boolean forceCancelSingleTouch, Sink sink) {
        if (pointerCount <= 0 || sink == null) return false;
        int stylusIdx = findStylusIndex(pointerCount, pointerIds, toolTypes, fromStylusSource);
        if (stylusIdx < 0) return false;

        float sx = xs[stylusIdx];
        float sy = ys[stylusIdx];
        int toolKind = resolveToolKind(toolTypes[stylusIdx], eraserToggle);

        switch (action) {
            case ACTION_HOVER_ENTER:
            case ACTION_HOVER_MOVE: {
                if (stylusDown) {
                    lastStylusActiveMs = nowMs;
                    return true;
                }
                if (action == ACTION_HOVER_ENTER || !stylusHovering) {
                    /* Cancel a resting single palm (<250ms, or forced when unengaged) while letting 2-finger pinches finish. */
                    if (activeGuestTouchCount == 1
                            && (forceCancelSingleTouch || (nowMs - firstTouchDownMs) < HOVER_CANCEL_PALM_WINDOW_MS)) {
                        cancelActiveTouchesToSuppressed(nowMs, sink);
                    } else if (hasCooldownHeldTouch) {
                        addSuppressed(cooldownHeldTouch.pid);
                        hasCooldownHeldTouch = false;
                    }
                }
                int prevPopup = stylusPopupId;
                stylusHovering = true;
                stylusPopupId = popupId;
                lockedStylusToolKind = toolKind;
                lastStylusActiveMs = nowMs;
                sink.onStylusHover(popupId, prevPopup, nowMs, stylusIdx, toolKind, sx, sy);
                return true;
            }
            case ACTION_HOVER_EXIT: {
                if (!stylusDown && stylusHovering && stylusPopupId == popupId) {
                    stylusHovering = false;
                    lastStylusActiveMs = nowMs;
                    sink.onStylusHoverExit(popupId, nowMs);
                }
                return true;
            }
            case ACTION_BUTTON_PRESS:
            case ACTION_BUTTON_RELEASE: {
                lastStylusActiveMs = nowMs;
                if (stylusDown) {
                    sink.onStylusButton(stylusPopupId, stylusPopupId, nowMs, stylusIdx,
                        lockedStylusToolKind, true, sx, sy);
                } else {
                    int prevPopup = stylusPopupId;
                    stylusHovering = true;
                    stylusPopupId = popupId;
                    lockedStylusToolKind = toolKind;
                    sink.onStylusButton(popupId, prevPopup, nowMs, stylusIdx, toolKind, false, sx, sy);
                }
                return true;
            }
            default:
                return false;
        }
    }

    /**
     * Clears hovering state when an external hover-exit timeout expires (e.g. after unpaired barrel buttons).
     * No-op if the stylus tip is currently down or not hovering.
     */
    void clearStylusHover(long nowMs) {
        if (!stylusDown && stylusHovering) {
            stylusHovering = false;
            lastStylusActiveMs = nowMs;
        }
    }

    /**
     * Cancels all active guest touches and clears suppressed/held finger state.
     */
    void cancelAllActiveTouches(long nowMs, Sink sink) {
        if (activeGuestTouchCount > 0) {
            int cancelPopup = activeTouchPopup;
            activeGuestTouchCount = 0;
            if (sink != null) sink.onTouchCancel(cancelPopup, nowMs);
        }
        suppressedCount = 0;
        hasCooldownHeldTouch = false;
    }

    /**
     * Cancels all active touches, stylus strokes, hover state, and cooldown on Activity lifecycle transitions.
     */
    void onLifecycleReset(long nowMs, Sink sink) {
        cancelAllActiveTouches(nowMs, sink);
        if (stylusDown) {
            int cancelPopup = stylusPopupId;
            stylusDown = false;
            stylusPointerId = -1;
            stylusHovering = false;
            if (sink != null) sink.onStylusCancel(cancelPopup, nowMs);
        } else if (stylusHovering) {
            int hoverPopup = stylusPopupId;
            stylusHovering = false;
            if (sink != null) sink.onStylusHoverExit(hoverPopup, nowMs);
        }
        lastStylusActiveMs = 0L;
    }

    /**
     * Cancels touches and stylus state targeting a popup that is closing.
     */
    void onPopupClosed(int popupId, long nowMs, Sink sink) {
        if (activeGuestTouchCount > 0 && activeTouchPopup == popupId) {
            activeGuestTouchCount = 0;
            if (sink != null) sink.onTouchCancel(popupId, nowMs);
        }
        if (hasCooldownHeldTouch && cooldownHeldTouch.popupId == popupId) {
            hasCooldownHeldTouch = false;
        }
        if (stylusDown && stylusPopupId == popupId) {
            stylusDown = false;
            stylusPointerId = -1;
            stylusHovering = false;
            lastStylusActiveMs = nowMs;
            if (sink != null) sink.onStylusCancel(popupId, nowMs);
        } else if (stylusHovering && stylusPopupId == popupId) {
            stylusHovering = false;
            lastStylusActiveMs = nowMs;
            if (sink != null) sink.onStylusHoverExit(popupId, nowMs);
        }
    }
}
