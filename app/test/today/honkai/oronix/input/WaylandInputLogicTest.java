package today.honkai.oronix.input;

import java.util.ArrayList;
import java.util.List;

public final class WaylandInputLogicTest {
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    private static final class RecordingSink implements WaylandInputLogic.Sink {
        final List<String> events = new ArrayList<>();

        void clear() { events.clear(); }

        @Override
        public void onTouchDown(int popupId, long timeMs, int pid, float x, float y) {
            events.add("TD:" + popupId + ":" + pid + ":" + (int) x + "," + (int) y);
        }

        @Override
        public void onTouchMotion(int popupId, long timeMs, int pid, float x, float y) {
            events.add("TM:" + popupId + ":" + pid + ":" + (int) x + "," + (int) y);
        }

        @Override
        public void onTouchUp(int popupId, long timeMs, int pid) {
            events.add("TU:" + popupId + ":" + pid);
        }

        @Override
        public void onTouchFrame(int popupId, long timeMs) {
            events.add("TF:" + popupId);
        }

        @Override
        public void onTouchCancel(int popupId, long timeMs) {
            events.add("TC:" + popupId);
        }

        @Override
        public void onStylusDown(int popupId, long timeMs, int stylusIdx, int toolKind, float x, float y) {
            events.add("SD:" + popupId + ":idx=" + stylusIdx + ":tk=" + toolKind + ":" + (int) x + "," + (int) y);
        }

        @Override
        public void onStylusMove(int popupId, long timeMs, int stylusIdx, int toolKind, float x, float y) {
            events.add("SM:" + popupId + ":idx=" + stylusIdx + ":tk=" + toolKind + ":" + (int) x + "," + (int) y);
        }

        @Override
        public void onStylusUp(int popupId, long timeMs, int stylusIdx, int toolKind, float x, float y) {
            events.add("SU:" + popupId + ":idx=" + stylusIdx + ":tk=" + toolKind + ":" + (int) x + "," + (int) y);
        }

        @Override
        public void onStylusCancel(int popupId, long timeMs) {
            events.add("SC:" + popupId);
        }

        @Override
        public void onStylusHover(int popupId, int prevPopupId, long timeMs, int stylusIdx, int toolKind, float x, float y) {
            events.add("SH:" + prevPopupId + "->" + popupId + ":idx=" + stylusIdx + ":tk=" + toolKind + ":" + (int) x + "," + (int) y);
        }

        @Override
        public void onStylusHoverExit(int popupId, long timeMs) {
            events.add("SX:" + popupId);
        }

        @Override
        public void onStylusButton(int popupId, int prevPopupId, long timeMs, int stylusIdx, int toolKind, boolean tipDown, float x, float y) {
            events.add("SB:" + prevPopupId + "->" + popupId + ":down=" + tipDown + ":tk=" + toolKind);
        }
    }

    private static void sendSingle(WaylandInputLogic logic, RecordingSink sink,
                                   int popupId, int action, long nowMs,
                                   int pid, int toolType, float x, float y,
                                   boolean canceled, boolean fromStylus, boolean eraserToggle) {
        logic.onTouchEvent(popupId, action, 0, nowMs, 1,
            new int[]{ pid }, new int[]{ toolType }, new float[]{ x }, new float[]{ y },
            canceled, fromStylus, eraserToggle, sink);
    }

    private static void sendHover(WaylandInputLogic logic, RecordingSink sink,
                                  int popupId, int action, long nowMs,
                                  int pid, int toolType, float x, float y, boolean eraserToggle) {
        logic.onStylusGenericMotion(popupId, action, nowMs, 1,
            new int[]{ pid }, new int[]{ toolType }, new float[]{ x }, new float[]{ y },
            true, eraserToggle, sink);
    }

    private static void testNormalZeroLatencyFinger() {
        WaylandInputLogic logic = new WaylandInputLogic();
        RecordingSink sink = new RecordingSink();

        sendSingle(logic, sink, 0, WaylandInputLogic.ACTION_DOWN, 100L, 0,
            WaylandInputLogic.TOOL_TYPE_FINGER, 50f, 60f, false, false, false);
        check(sink.events.equals(List.of("TD:0:0:50,60", "TF:0")), "normal finger down passes immediately with 0ms latency");
        check(logic.activeGuestTouchCount() == 1, "active guest touch count is 1");

        sink.clear();
        sendSingle(logic, sink, 0, WaylandInputLogic.ACTION_MOVE, 116L, 0,
            WaylandInputLogic.TOOL_TYPE_FINGER, 70f, 80f, false, false, false);
        check(sink.events.equals(List.of("TM:0:0:70,80", "TF:0")), "normal finger move forwarded");

        sink.clear();
        sendSingle(logic, sink, 0, WaylandInputLogic.ACTION_UP, 132L, 0,
            WaylandInputLogic.TOOL_TYPE_FINGER, 70f, 80f, false, false, false);
        check(sink.events.equals(List.of("TU:0:0", "TF:0")), "normal finger up forwarded");
        check(logic.activeGuestTouchCount() == 0, "active guest touch count returns to 0");
    }

    private static void testPalmFirstThenStylusJoins() {
        WaylandInputLogic logic = new WaylandInputLogic();
        RecordingSink sink = new RecordingSink();

        /* Palm lands first at idx=0 */
        sendSingle(logic, sink, 0, WaylandInputLogic.ACTION_DOWN, 1000L, 0,
            WaylandInputLogic.TOOL_TYPE_FINGER, 500f, 600f, false, false, false);
        check(sink.events.equals(List.of("TD:0:0:500,600", "TF:0")), "palm initial down before pen known");

        /* Stylus joins at idx=1 (ACTION_POINTER_DOWN) -> must cancel palm, suppress pid=0, start stylus at idx=1 */
        sink.clear();
        logic.onTouchEvent(0, WaylandInputLogic.ACTION_POINTER_DOWN, 1, 1020L, 2,
            new int[]{ 0, 1 },
            new int[]{ WaylandInputLogic.TOOL_TYPE_FINGER, WaylandInputLogic.TOOL_TYPE_STYLUS },
            new float[]{ 502f, 200f },
            new float[]{ 602f, 300f },
            false, true, false, sink);
        check(sink.events.equals(List.of("TC:0", "SD:0:idx=1:tk=0:200,300")),
            "stylus joining cancels active palm and starts stylus at idx=1");
        check(logic.isStylusDown() && logic.stylusPointerId() == 1, "stylus tracking pointerId=1");
        check(logic.activeGuestTouchCount() == 0 && logic.isSuppressed(0), "palm moved to suppressedPointerIds");

        /* Move with both pointers: only stylus at idx=1 emitted */
        sink.clear();
        logic.onTouchEvent(0, WaylandInputLogic.ACTION_MOVE, 0, 1036L, 2,
            new int[]{ 0, 1 },
            new int[]{ WaylandInputLogic.TOOL_TYPE_FINGER, WaylandInputLogic.TOOL_TYPE_STYLUS },
            new float[]{ 510f, 215f },
            new float[]{ 610f, 315f },
            false, true, false, sink);
        check(sink.events.equals(List.of("SM:0:idx=1:tk=0:215,315")), "move uses stylus idx=1, ignores palm idx=0");

        /* Stylus lifts via ACTION_POINTER_UP(idx=1) while palm stays down */
        sink.clear();
        logic.onTouchEvent(0, WaylandInputLogic.ACTION_POINTER_UP, 1, 1050L, 2,
            new int[]{ 0, 1 },
            new int[]{ WaylandInputLogic.TOOL_TYPE_FINGER, WaylandInputLogic.TOOL_TYPE_STYLUS },
            new float[]{ 512f, 225f },
            new float[]{ 612f, 325f },
            false, true, false, sink);
        check(sink.events.equals(List.of("SU:0:idx=1:tk=0:225,325")), "stylus pointer up immediately emits TABLET_UP");
        check(!logic.isStylusDown() && logic.stylusPointerId() == -1, "stylus state cleared on lift");
        check(logic.lastStylusActiveMs() == 1050L, "lastStylusActiveMs refreshed on lift");
        check(logic.isSuppressed(0), "palm remains suppressed after stylus lifts");

        /* Lingering palm moves and lifts -> ZERO fly-lines, ZERO touch events */
        sink.clear();
        sendSingle(logic, sink, 0, WaylandInputLogic.ACTION_MOVE, 1070L, 0,
            WaylandInputLogic.TOOL_TYPE_FINGER, 520f, 620f, false, false, false);
        sendSingle(logic, sink, 0, WaylandInputLogic.ACTION_UP, 1090L, 0,
            WaylandInputLogic.TOOL_TYPE_FINGER, 520f, 620f, false, false, false);
        check(sink.events.isEmpty(), "lingering palm after stylus lift emits nothing (zero fly-line)");
        check(!logic.isSuppressed(0), "palm removed from suppressed set on UP");
    }

    private static void testStylusFirstThenPalmThenStylusLift() {
        WaylandInputLogic logic = new WaylandInputLogic();
        RecordingSink sink = new RecordingSink();

        /* Stylus lands first at idx=0 */
        sendSingle(logic, sink, 0, WaylandInputLogic.ACTION_DOWN, 2000L, 0,
            WaylandInputLogic.TOOL_TYPE_STYLUS, 100f, 100f, false, true, false);
        check(sink.events.equals(List.of("SD:0:idx=0:tk=0:100,100")), "stylus down at idx=0");

        /* Palm joins at idx=1 */
        sink.clear();
        logic.onTouchEvent(0, WaylandInputLogic.ACTION_POINTER_DOWN, 1, 2010L, 2,
            new int[]{ 0, 1 },
            new int[]{ WaylandInputLogic.TOOL_TYPE_STYLUS, WaylandInputLogic.TOOL_TYPE_FINGER },
            new float[]{ 105f, 600f },
            new float[]{ 105f, 700f },
            false, true, false, sink);
        check(sink.events.isEmpty(), "palm joining active stylus emits no events");
        check(logic.isSuppressed(1) && logic.isStylusDown(), "palm suppressed while stylus stays down");

        /* Stylus lifts via ACTION_POINTER_UP(idx=0) while palm stays down */
        sink.clear();
        logic.onTouchEvent(0, WaylandInputLogic.ACTION_POINTER_UP, 0, 2030L, 2,
            new int[]{ 0, 1 },
            new int[]{ WaylandInputLogic.TOOL_TYPE_STYLUS, WaylandInputLogic.TOOL_TYPE_FINGER },
            new float[]{ 120f, 605f },
            new float[]{ 120f, 705f },
            false, true, false, sink);
        check(sink.events.equals(List.of("SU:0:idx=0:tk=0:120,120")), "stylus lifts cleanly at idx=0");
        check(!logic.isStylusDown() && logic.stylusPointerId() == -1, "stylus cleared");
        check(logic.isSuppressed(1), "palm pid=1 stays suppressed");

        /* Palm moves even past 300ms cooldown and lifts -> zero fly-lines */
        sink.clear();
        sendSingle(logic, sink, 0, WaylandInputLogic.ACTION_MOVE, 2400L, 1,
            WaylandInputLogic.TOOL_TYPE_FINGER, 620f, 720f, false, false, false);
        sendSingle(logic, sink, 0, WaylandInputLogic.ACTION_UP, 2450L, 1,
            WaylandInputLogic.TOOL_TYPE_FINGER, 620f, 720f, false, false, false);
        check(sink.events.isEmpty(), "palm move/up after stylus lift emits nothing");

        /* Variant: palm lifts BEFORE stylus lifts -> stylus stroke continues uninterrupted */
        sendSingle(logic, sink, 0, WaylandInputLogic.ACTION_DOWN, 3000L, 0,
            WaylandInputLogic.TOOL_TYPE_STYLUS, 10f, 10f, false, true, false);
        logic.onTouchEvent(0, WaylandInputLogic.ACTION_POINTER_DOWN, 1, 3010L, 2,
            new int[]{ 0, 1 },
            new int[]{ WaylandInputLogic.TOOL_TYPE_STYLUS, WaylandInputLogic.TOOL_TYPE_FINGER },
            new float[]{ 15f, 400f },
            new float[]{ 15f, 400f },
            false, true, false, sink);
        sink.clear();
        logic.onTouchEvent(0, WaylandInputLogic.ACTION_POINTER_UP, 1, 3020L, 2,
            new int[]{ 0, 1 },
            new int[]{ WaylandInputLogic.TOOL_TYPE_STYLUS, WaylandInputLogic.TOOL_TYPE_FINGER },
            new float[]{ 20f, 400f },
            new float[]{ 20f, 400f },
            false, true, false, sink);
        check(sink.events.isEmpty() && logic.isStylusDown() && !logic.isSuppressed(1),
            "palm lifting before stylus leaves stylus active");
        sendSingle(logic, sink, 0, WaylandInputLogic.ACTION_MOVE, 3030L, 0,
            WaylandInputLogic.TOOL_TYPE_STYLUS, 30f, 30f, false, true, false);
        sendSingle(logic, sink, 0, WaylandInputLogic.ACTION_UP, 3040L, 0,
            WaylandInputLogic.TOOL_TYPE_STYLUS, 40f, 40f, false, true, false);
        check(sink.events.equals(List.of("SM:0:idx=0:tk=0:30,30", "SU:0:idx=0:tk=0:40,40")),
            "stylus completes stroke normally after palm lifts first");
    }

    private static void testIndependentTouchscreenStreamDuringStylus() {
        WaylandInputLogic logic = new WaylandInputLogic();
        RecordingSink sink = new RecordingSink();

        /* Digitizer stylus down with pid=0 */
        sendSingle(logic, sink, 0, WaylandInputLogic.ACTION_DOWN, 1000L, 0,
            WaylandInputLogic.TOOL_TYPE_STYLUS, 100f, 100f, false, true, false);
        check(sink.events.equals(List.of("SD:0:idx=0:tk=0:100,100")), "stylus down pid=0");

        /* Separate SOURCE_TOUCHSCREEN stream arrives ALSO using pid=0 -> MUST NOT touch stylus! */
        sink.clear();
        sendSingle(logic, sink, 0, WaylandInputLogic.ACTION_DOWN, 1010L, 0,
            WaylandInputLogic.TOOL_TYPE_FINGER, 900f, 900f, false, false, false);
        sendSingle(logic, sink, 0, WaylandInputLogic.ACTION_MOVE, 1020L, 0,
            WaylandInputLogic.TOOL_TYPE_FINGER, 910f, 910f, false, false, false);
        sendSingle(logic, sink, 0, WaylandInputLogic.ACTION_CANCEL, 1025L, 0,
            WaylandInputLogic.TOOL_TYPE_FINGER, 910f, 910f, true, false, false);
        check(sink.events.isEmpty(), "independent touchscreen stream during stylus emits nothing");
        check(logic.isStylusDown() && logic.stylusPointerId() == 0, "touchscreen CANCEL does NOT cut active stylus stroke");

        /* Stylus continues drawing uninterrupted */
        sendSingle(logic, sink, 0, WaylandInputLogic.ACTION_MOVE, 1030L, 0,
            WaylandInputLogic.TOOL_TYPE_STYLUS, 120f, 120f, false, true, false);
        check(sink.events.equals(List.of("SM:0:idx=0:tk=0:120,120")), "stylus continues seamlessly");

        /* Another touchscreen palm lands while stylus is down, and lingers after stylus lifts */
        sink.clear();
        sendSingle(logic, sink, 0, WaylandInputLogic.ACTION_DOWN, 1035L, 0,
            WaylandInputLogic.TOOL_TYPE_FINGER, 850f, 850f, false, false, false);
        sendSingle(logic, sink, 0, WaylandInputLogic.ACTION_UP, 1040L, 0,
            WaylandInputLogic.TOOL_TYPE_STYLUS, 130f, 130f, false, true, false);
        check(sink.events.equals(List.of("SU:0:idx=0:tk=0:130,130")), "stylus lifts cleanly");

        sink.clear();
        sendSingle(logic, sink, 0, WaylandInputLogic.ACTION_MOVE, 1050L, 0,
            WaylandInputLogic.TOOL_TYPE_FINGER, 860f, 860f, false, false, false);
        sendSingle(logic, sink, 0, WaylandInputLogic.ACTION_UP, 1060L, 0,
            WaylandInputLogic.TOOL_TYPE_FINGER, 860f, 860f, false, false, false);
        check(sink.events.isEmpty(), "lingering independent touchscreen palm stays suppressed after stylus up");
    }

    private static void testHoverSuppressionAndRestingPalmCancel() {
        WaylandInputLogic logic = new WaylandInputLogic();
        RecordingSink sink = new RecordingSink();

        /* 1. Hovering suppresses new finger touches on canvas & popups */
        sendHover(logic, sink, 0, WaylandInputLogic.ACTION_HOVER_ENTER, 1000L, 0,
            WaylandInputLogic.TOOL_TYPE_STYLUS, 200f, 200f, false);
        check(logic.isStylusHovering(), "stylus hovering active");
        sink.clear();
        sendSingle(logic, sink, 0, WaylandInputLogic.ACTION_DOWN, 1010L, 0,
            WaylandInputLogic.TOOL_TYPE_FINGER, 400f, 400f, false, false, false);
        sendSingle(logic, sink, 2, WaylandInputLogic.ACTION_DOWN, 1015L, 1,
            WaylandInputLogic.TOOL_TYPE_FINGER, 50f, 50f, false, false, false);
        check(sink.events.isEmpty(), "finger touches on canvas and popup rejected while stylus hovering");

        /* Exit hover and wait past cooldown */
        sendHover(logic, sink, 0, WaylandInputLogic.ACTION_HOVER_EXIT, 1020L, 0,
            WaylandInputLogic.TOOL_TYPE_STYLUS, 200f, 200f, false);
        check(!logic.isStylusHovering(), "hover exited");

        /* 2. Single resting palm (<250ms) gets immediately canceled when HOVER_ENTER arrives */
        sink.clear();
        sendSingle(logic, sink, 0, WaylandInputLogic.ACTION_DOWN, 2000L, 0,
            WaylandInputLogic.TOOL_TYPE_FINGER, 500f, 500f, false, false, false);
        check(sink.events.equals(List.of("TD:0:0:500,500", "TF:0")), "normal down at t=2000");

        sink.clear();
        sendHover(logic, sink, 0, WaylandInputLogic.ACTION_HOVER_ENTER, 2200L, 0,
            WaylandInputLogic.TOOL_TYPE_STYLUS, 200f, 200f, false);
        check(sink.events.equals(List.of("TC:0", "SH:0->0:idx=0:tk=0:200,200")),
            "hover enter <250ms cancels resting single palm");
        check(logic.activeGuestTouchCount() == 0 && logic.isSuppressed(0), "canceled resting palm moved to suppressed");

        sink.clear();
        sendSingle(logic, sink, 0, WaylandInputLogic.ACTION_MOVE, 2220L, 0,
            WaylandInputLogic.TOOL_TYPE_FINGER, 505f, 505f, false, false, false);
        sendSingle(logic, sink, 0, WaylandInputLogic.ACTION_UP, 2240L, 0,
            WaylandInputLogic.TOOL_TYPE_FINGER, 505f, 505f, false, false, false);
        check(sink.events.isEmpty(), "canceled resting palm emits no subsequent move/up");

        sendHover(logic, sink, 0, WaylandInputLogic.ACTION_HOVER_EXIT, 2250L, 0,
            WaylandInputLogic.TOOL_TYPE_STYLUS, 200f, 200f, false);

        /* 3. Already-active 2-finger pinch is PRESERVED when HOVER_ENTER arrives */
        sink.clear();
        sendSingle(logic, sink, 0, WaylandInputLogic.ACTION_DOWN, 3000L, 0,
            WaylandInputLogic.TOOL_TYPE_FINGER, 100f, 100f, false, false, false);
        logic.onTouchEvent(0, WaylandInputLogic.ACTION_POINTER_DOWN, 1, 3020L, 2,
            new int[]{ 0, 1 },
            new int[]{ WaylandInputLogic.TOOL_TYPE_FINGER, WaylandInputLogic.TOOL_TYPE_FINGER },
            new float[]{ 100f, 300f }, new float[]{ 100f, 300f },
            false, false, false, sink);
        check(logic.activeGuestTouchCount() == 2, "2-finger pinch active");

        sink.clear();
        sendHover(logic, sink, 0, WaylandInputLogic.ACTION_HOVER_ENTER, 3100L, 0,
            WaylandInputLogic.TOOL_TYPE_STYLUS, 200f, 200f, false);
        check(sink.events.equals(List.of("SH:0->0:idx=0:tk=0:200,200")),
            "hover enter does NOT cancel active 2-finger pinch");
        check(logic.activeGuestTouchCount() == 2, "2-finger pinch preserved");

        sink.clear();
        logic.onTouchEvent(0, WaylandInputLogic.ACTION_MOVE, 0, 3120L, 2,
            new int[]{ 0, 1 },
            new int[]{ WaylandInputLogic.TOOL_TYPE_FINGER, WaylandInputLogic.TOOL_TYPE_FINGER },
            new float[]{ 90f, 310f }, new float[]{ 90f, 310f },
            false, false, false, sink);
        check(sink.events.equals(List.of("TM:0:0:90,90", "TM:0:1:310,310", "TF:0")),
            "preserved 2-finger pinch continues moving naturally");
        logic.onTouchEvent(0, WaylandInputLogic.ACTION_POINTER_UP, 1, 3140L, 2,
            new int[]{ 0, 1 },
            new int[]{ WaylandInputLogic.TOOL_TYPE_FINGER, WaylandInputLogic.TOOL_TYPE_FINGER },
            new float[]{ 90f, 310f }, new float[]{ 90f, 310f },
            false, false, false, sink);
        sendSingle(logic, sink, 0, WaylandInputLogic.ACTION_UP, 3150L, 0,
            WaylandInputLogic.TOOL_TYPE_FINGER, 90f, 90f, false, false, false);
        check(logic.activeGuestTouchCount() == 0, "pinch finishes cleanly");

        /* 4. Single-finger drag >=250ms old is NOT canceled by HOVER_ENTER */
        sendHover(logic, sink, 0, WaylandInputLogic.ACTION_HOVER_EXIT, 3200L, 0,
            WaylandInputLogic.TOOL_TYPE_STYLUS, 200f, 200f, false);
        sink.clear();
        sendSingle(logic, sink, 0, WaylandInputLogic.ACTION_DOWN, 4000L, 0,
            WaylandInputLogic.TOOL_TYPE_FINGER, 100f, 100f, false, false, false);
        sink.clear();
        sendHover(logic, sink, 0, WaylandInputLogic.ACTION_HOVER_ENTER, 4250L, 0,
            WaylandInputLogic.TOOL_TYPE_STYLUS, 200f, 200f, false);
        check(sink.events.equals(List.of("SH:0->0:idx=0:tk=0:200,200")),
            "hover enter at >=250ms does not cancel deliberate single-finger drag");
        check(logic.activeGuestTouchCount() == 1, "single-finger drag remains active");
    }

    private static void testCooldownSolePalmVsTwoFingerBreakout() {
        WaylandInputLogic logic = new WaylandInputLogic();
        RecordingSink sink = new RecordingSink();

        /* End a stylus stroke at t=1000 -> starts 300ms cooldown [1000, 1300) */
        sendSingle(logic, sink, 0, WaylandInputLogic.ACTION_DOWN, 900L, 0,
            WaylandInputLogic.TOOL_TYPE_STYLUS, 50f, 50f, false, true, false);
        sendSingle(logic, sink, 0, WaylandInputLogic.ACTION_UP, 1000L, 0,
            WaylandInputLogic.TOOL_TYPE_STYLUS, 60f, 60f, false, true, false);

        /* 1. Sole finger during cooldown is held and silently discarded on move/up */
        sink.clear();
        sendSingle(logic, sink, 0, WaylandInputLogic.ACTION_DOWN, 1100L, 0,
            WaylandInputLogic.TOOL_TYPE_FINGER, 400f, 400f, false, false, false);
        check(sink.events.isEmpty() && logic.hasCooldownHeldTouch(), "sole finger held during cooldown");

        sendSingle(logic, sink, 0, WaylandInputLogic.ACTION_MOVE, 1200L, 0,
            WaylandInputLogic.TOOL_TYPE_FINGER, 410f, 410f, false, false, false);
        sendSingle(logic, sink, 0, WaylandInputLogic.ACTION_MOVE, 1450L, 0,
            WaylandInputLogic.TOOL_TYPE_FINGER, 420f, 420f, false, false, false);
        sendSingle(logic, sink, 0, WaylandInputLogic.ACTION_UP, 1500L, 0,
            WaylandInputLogic.TOOL_TYPE_FINGER, 420f, 420f, false, false, false);
        check(sink.events.isEmpty() && !logic.hasCooldownHeldTouch(), "sole palm during cooldown silently discarded");

        /* 2. After cooldown expires (>=300ms), normal finger passes with 0ms latency */
        sendSingle(logic, sink, 0, WaylandInputLogic.ACTION_DOWN, 1600L, 0,
            WaylandInputLogic.TOOL_TYPE_FINGER, 80f, 90f, false, false, false);
        check(sink.events.equals(List.of("TD:0:0:80,90", "TF:0")), "post-cooldown finger passes with 0ms latency");
        sendSingle(logic, sink, 0, WaylandInputLogic.ACTION_UP, 1650L, 0,
            WaylandInputLogic.TOOL_TYPE_FINGER, 80f, 90f, false, false, false);

        /* 3. Post-hover-exit cooldown + 2-finger pinch breakout */
        sendHover(logic, sink, 0, WaylandInputLogic.ACTION_HOVER_ENTER, 2000L, 0,
            WaylandInputLogic.TOOL_TYPE_STYLUS, 100f, 100f, false);
        sendHover(logic, sink, 0, WaylandInputLogic.ACTION_HOVER_EXIT, 2050L, 0,
            WaylandInputLogic.TOOL_TYPE_STYLUS, 100f, 100f, false);

        sink.clear();
        sendSingle(logic, sink, 0, WaylandInputLogic.ACTION_DOWN, 2100L, 0,
            WaylandInputLogic.TOOL_TYPE_FINGER, 150f, 200f, false, false, false);
        check(sink.events.isEmpty() && logic.hasCooldownHeldTouch(), "1st finger held during hover-exit cooldown");

        /* Move 1st finger slightly before 2nd finger lands */
        sendSingle(logic, sink, 0, WaylandInputLogic.ACTION_MOVE, 2110L, 0,
            WaylandInputLogic.TOOL_TYPE_FINGER, 155f, 205f, false, false, false);
        check(sink.events.isEmpty(), "held sole finger move still silent");

        /* Canceled 2nd finger or TOOL_TYPE_PALM_RAW 2nd finger must NOT break out */
        logic.onTouchEvent(0, WaylandInputLogic.ACTION_POINTER_DOWN, 1, 2115L, 2,
            new int[]{ 0, 1 },
            new int[]{ WaylandInputLogic.TOOL_TYPE_FINGER, WaylandInputLogic.TOOL_TYPE_PALM_RAW },
            new float[]{ 155f, 500f }, new float[]{ 205f, 500f },
            false, false, false, sink);
        check(sink.events.isEmpty() && logic.hasCooldownHeldTouch() && logic.isSuppressed(1),
            "raw palm 2nd pointer does NOT trigger pinch breakout");
        logic.onTouchEvent(0, WaylandInputLogic.ACTION_POINTER_UP, 1, 2118L, 2,
            new int[]{ 0, 1 },
            new int[]{ WaylandInputLogic.TOOL_TYPE_FINGER, WaylandInputLogic.TOOL_TYPE_PALM_RAW },
            new float[]{ 155f, 500f }, new float[]{ 205f, 500f },
            true, false, false, sink);
        check(sink.events.isEmpty(), "suppressed palm lift silent");

        /* Valid 2nd finger arrives -> immediately ends cooldown and emits both fingers + frame */
        logic.onTouchEvent(0, WaylandInputLogic.ACTION_POINTER_DOWN, 1, 2120L, 2,
            new int[]{ 0, 2 },
            new int[]{ WaylandInputLogic.TOOL_TYPE_FINGER, WaylandInputLogic.TOOL_TYPE_FINGER },
            new float[]{ 158f, 350f }, new float[]{ 208f, 400f },
            false, false, false, sink);
        check(sink.events.equals(List.of("TD:0:0:158,208", "TD:0:2:350,400", "TF:0")),
            "2nd valid finger breaks out of cooldown and emits both downs + frame");
        check(!logic.hasCooldownHeldTouch() && !logic.isInPalmCooldown(2125L) && logic.activeGuestTouchCount() == 2,
            "cooldown ended and 2 active touches tracked");
    }

    private static void testFlagCanceledAndRawPalmToolType() {
        WaylandInputLogic logic = new WaylandInputLogic();
        RecordingSink sink = new RecordingSink();

        /* 1. Raw TOOL_TYPE_PALM_RAW (5) on DOWN goes straight to suppressedPointerIds */
        sendSingle(logic, sink, 0, WaylandInputLogic.ACTION_DOWN, 100L, 0,
            WaylandInputLogic.TOOL_TYPE_PALM_RAW, 400f, 400f, false, false, false);
        sendSingle(logic, sink, 0, WaylandInputLogic.ACTION_MOVE, 110L, 0,
            WaylandInputLogic.TOOL_TYPE_PALM_RAW, 410f, 410f, false, false, false);
        sendSingle(logic, sink, 0, WaylandInputLogic.ACTION_UP, 120L, 0,
            WaylandInputLogic.TOOL_TYPE_PALM_RAW, 410f, 410f, false, false, false);
        check(sink.events.isEmpty() && logic.activeGuestTouchCount() == 0 && logic.suppressedCount() == 0,
            "raw TOOL_TYPE_PALM_RAW suppressed throughout lifecycle");

        /* 2. FLAG_CANCELED on suppressed pointer -> noop */
        sendSingle(logic, sink, 0, WaylandInputLogic.ACTION_DOWN, 200L, 0,
            WaylandInputLogic.TOOL_TYPE_FINGER, 100f, 100f, false, false, false);
        logic.onTouchEvent(0, WaylandInputLogic.ACTION_POINTER_DOWN, 1, 210L, 2,
            new int[]{ 0, 1 },
            new int[]{ WaylandInputLogic.TOOL_TYPE_FINGER, WaylandInputLogic.TOOL_TYPE_PALM_RAW },
            new float[]{ 100f, 500f }, new float[]{ 100f, 500f },
            false, false, false, sink);
        sink.clear();
        logic.onTouchEvent(0, WaylandInputLogic.ACTION_POINTER_UP, 1, 220L, 2,
            new int[]{ 0, 1 },
            new int[]{ WaylandInputLogic.TOOL_TYPE_FINGER, WaylandInputLogic.TOOL_TYPE_PALM_RAW },
            new float[]{ 100f, 500f }, new float[]{ 100f, 500f },
            true, false, false, sink);
        check(sink.events.isEmpty() && !logic.isSuppressed(1) && logic.activeGuestTouchCount() == 1,
            "FLAG_CANCELED on suppressed pointer emits nothing and preserves primary finger");

        /* 3. FLAG_CANCELED on sole active pointer (ACTION_POINTER_UP with another suppressed/unknown pointer) -> TOUCH_CANCEL */
        sink.clear();
        logic.onTouchEvent(0, WaylandInputLogic.ACTION_POINTER_UP, 0, 230L, 2,
            new int[]{ 0, 2 },
            new int[]{ WaylandInputLogic.TOOL_TYPE_FINGER, WaylandInputLogic.TOOL_TYPE_PALM_RAW },
            new float[]{ 100f, 500f }, new float[]{ 100f, 500f },
            true, false, false, sink);
        check(sink.events.equals(List.of("TC:0")),
            "FLAG_CANCELED on sole active pointer emits wl_touch.cancel (never phantom click up)");
        check(logic.activeGuestTouchCount() == 0, "active touches cleared after cancel");

        /* 4. FLAG_CANCELED on secondary pointer when 2 pointers are active -> single UP + frame, primary preserved */
        sink.clear();
        sendSingle(logic, sink, 0, WaylandInputLogic.ACTION_DOWN, 300L, 0,
            WaylandInputLogic.TOOL_TYPE_FINGER, 100f, 100f, false, false, false);
        logic.onTouchEvent(0, WaylandInputLogic.ACTION_POINTER_DOWN, 1, 310L, 2,
            new int[]{ 0, 1 },
            new int[]{ WaylandInputLogic.TOOL_TYPE_FINGER, WaylandInputLogic.TOOL_TYPE_FINGER },
            new float[]{ 100f, 600f }, new float[]{ 100f, 600f },
            false, false, false, sink);
        sink.clear();
        logic.onTouchEvent(0, WaylandInputLogic.ACTION_POINTER_UP, 1, 320L, 2,
            new int[]{ 0, 1 },
            new int[]{ WaylandInputLogic.TOOL_TYPE_FINGER, WaylandInputLogic.TOOL_TYPE_FINGER },
            new float[]{ 105f, 605f }, new float[]{ 105f, 605f },
            true, false, false, sink);
        check(sink.events.equals(List.of("TU:0:1", "TF:0")),
            "FLAG_CANCELED on 2nd active pointer emits single up + frame");
        check(logic.activeGuestTouchCount() == 1 && logic.isActiveGuestTouch(0),
            "primary drag pid=0 preserved after secondary palm canceled");

        sink.clear();
        sendSingle(logic, sink, 0, WaylandInputLogic.ACTION_MOVE, 330L, 0,
            WaylandInputLogic.TOOL_TYPE_FINGER, 120f, 130f, false, false, false);
        check(sink.events.equals(List.of("TM:0:0:120,130", "TF:0")), "primary drag continues smoothly");

        /* 5. Dynamic upgrade to TOOL_TYPE_PALM_RAW during ACTION_MOVE cancels sole active touch */
        sink.clear();
        sendSingle(logic, sink, 0, WaylandInputLogic.ACTION_MOVE, 340L, 0,
            WaylandInputLogic.TOOL_TYPE_PALM_RAW, 125f, 135f, false, false, false);
        check(sink.events.equals(List.of("TC:0")) && logic.isSuppressed(0) && logic.activeGuestTouchCount() == 0,
            "mid-move upgrade to TOOL_TYPE_PALM_RAW cancels sole touch");
    }

    private static void testCrossPopupAndLetterboxAndHoverTransition() {
        WaylandInputLogic logic = new WaylandInputLogic();
        RecordingSink sink = new RecordingSink();

        /* Idle state: letterbox finger NOT suppressed */
        check(!logic.shouldSuppressLetterboxTouch(100L, false, false), "idle letterbox finger allowed");

        /* Stylus down on main canvas (popupId=0): popup finger AND letterbox finger suppressed */
        sendSingle(logic, sink, 0, WaylandInputLogic.ACTION_DOWN, 1000L, 0,
            WaylandInputLogic.TOOL_TYPE_STYLUS, 200f, 200f, false, true, false);
        check(logic.shouldSuppressLetterboxTouch(1010L, false, false), "letterbox finger suppressed while stylus down");
        check(!logic.shouldSuppressLetterboxTouch(1010L, true, false), "letterbox stylus allowed");
        check(!logic.shouldSuppressLetterboxTouch(1010L, false, true), "letterbox mouse allowed");

        sink.clear();
        sendSingle(logic, sink, 7, WaylandInputLogic.ACTION_DOWN, 1015L, 0,
            WaylandInputLogic.TOOL_TYPE_FINGER, 30f, 30f, false, false, false);
        check(sink.events.isEmpty(), "palm on popup suppressed while stylus down on main canvas");

        /* Lift stylus -> cooldown suppresses letterbox finger, allows mouse/stylus */
        sendSingle(logic, sink, 0, WaylandInputLogic.ACTION_UP, 1050L, 0,
            WaylandInputLogic.TOOL_TYPE_STYLUS, 210f, 210f, false, true, false);
        check(logic.shouldSuppressLetterboxTouch(1200L, false, false), "letterbox finger suppressed during 300ms cooldown");
        check(!logic.shouldSuppressLetterboxTouch(1350L, false, false), "letterbox finger allowed after 300ms cooldown");

        /* Stylus down on popup (popupId=7): main canvas (popupId=0) palm suppressed */
        sink.clear();
        sendSingle(logic, sink, 7, WaylandInputLogic.ACTION_DOWN, 2000L, 0,
            WaylandInputLogic.TOOL_TYPE_STYLUS, 40f, 40f, false, true, false);
        check(sink.events.equals(List.of("SD:7:idx=0:tk=0:40,40")), "stylus down on popup 7");
        sink.clear();
        sendSingle(logic, sink, 0, WaylandInputLogic.ACTION_DOWN, 2010L, 0,
            WaylandInputLogic.TOOL_TYPE_FINGER, 600f, 600f, false, false, false);
        check(sink.events.isEmpty(), "palm on main canvas suppressed while stylus down on popup 7");
        sendSingle(logic, sink, 7, WaylandInputLogic.ACTION_UP, 2050L, 0,
            WaylandInputLogic.TOOL_TYPE_STYLUS, 45f, 45f, false, true, false);

        /* Cross-popup hover transition reports prevPopupId before switching, and ignores stale exit on old popup */
        sink.clear();
        sendHover(logic, sink, 0, WaylandInputLogic.ACTION_HOVER_ENTER, 3000L, 0,
            WaylandInputLogic.TOOL_TYPE_STYLUS, 100f, 100f, false);
        sendHover(logic, sink, 7, WaylandInputLogic.ACTION_HOVER_ENTER, 3010L, 0,
            WaylandInputLogic.TOOL_TYPE_STYLUS, 10f, 10f, false);
        sendHover(logic, sink, 0, WaylandInputLogic.ACTION_HOVER_EXIT, 3012L, 0,
            WaylandInputLogic.TOOL_TYPE_STYLUS, 100f, 100f, false);
        check(sink.events.equals(List.of("SH:7->0:idx=0:tk=0:100,100", "SH:0->7:idx=0:tk=0:10,10")),
            "cross-popup hover carries prevPopupId=7->0->7 and ignores stale exit on old popup 0");
        check(logic.isStylusHovering() && logic.stylusPopupId() == 7, "still hovering on popup 7");
        check(logic.shouldSuppressLetterboxTouch(3020L, false, false), "letterbox suppressed while hovering on popup 7");
    }

    private static void testLockedStylusToolKindAndLifecycleReset() {
        WaylandInputLogic logic = new WaylandInputLogic();
        RecordingSink sink = new RecordingSink();

        /* Tool kind locked to PEN while tip is down even if eraserToggle flips or toolType flickers */
        sendSingle(logic, sink, 0, WaylandInputLogic.ACTION_DOWN, 1000L, 0,
            WaylandInputLogic.TOOL_TYPE_STYLUS, 10f, 10f, false, true, false);
        sendSingle(logic, sink, 0, WaylandInputLogic.ACTION_MOVE, 1010L, 0,
            WaylandInputLogic.TOOL_TYPE_ERASER, 20f, 20f, false, true, true);
        sendHover(logic, sink, 0, WaylandInputLogic.ACTION_BUTTON_PRESS, 1015L, 0,
            WaylandInputLogic.TOOL_TYPE_ERASER, 20f, 20f, true);
        sendSingle(logic, sink, 0, WaylandInputLogic.ACTION_UP, 1020L, 0,
            WaylandInputLogic.TOOL_TYPE_ERASER, 30f, 30f, false, true, true);
        check(sink.events.equals(List.of(
            "SD:0:idx=0:tk=0:10,10",
            "SM:0:idx=0:tk=0:20,20",
            "SB:0->0:down=true:tk=0",
            "SU:0:idx=0:tk=0:30,30")), "stylus toolKind stays locked to PEN throughout active stroke");

        /* Next stroke picks up eraser toggle cleanly */
        sink.clear();
        sendSingle(logic, sink, 0, WaylandInputLogic.ACTION_DOWN, 1050L, 0,
            WaylandInputLogic.TOOL_TYPE_STYLUS, 40f, 40f, false, true, true);
        check(sink.events.equals(List.of("SD:0:idx=0:tk=1:40,40")), "next stroke uses eraser toolKind=1");

        /* Lifecycle reset cancels active stylus and resets all state cleanly */
        sink.clear();
        logic.onLifecycleReset(1060L, sink);
        check(sink.events.equals(List.of("SC:0")), "lifecycle reset cancels active stylus");
        check(!logic.isStylusDown() && logic.stylusPointerId() == -1 && !logic.isStylusHovering()
            && logic.lastStylusActiveMs() == 0L, "lifecycle reset clears all stylus and cooldown state");

        /* Lifecycle reset with active touches emits single TC and second reset is noop */
        sink.clear();
        sendSingle(logic, sink, 0, WaylandInputLogic.ACTION_DOWN, 2000L, 0,
            WaylandInputLogic.TOOL_TYPE_FINGER, 50f, 50f, false, false, false);
        sink.clear();
        logic.onLifecycleReset(2010L, sink);
        check(sink.events.equals(List.of("TC:0")), "lifecycle reset cancels active guest touches");
        sink.clear();
        logic.onLifecycleReset(2020L, sink);
        check(sink.events.isEmpty(), "second lifecycle reset when idle is a no-op");

        /* onPopupClosed cancels matching popup only, leaves main canvas untouched */
        sendSingle(logic, sink, 0, WaylandInputLogic.ACTION_DOWN, 3000L, 0,
            WaylandInputLogic.TOOL_TYPE_FINGER, 50f, 50f, false, false, false);
        sink.clear();
        logic.onPopupClosed(5, 3010L, sink);
        check(sink.events.isEmpty() && logic.activeGuestTouchCount() == 1,
            "closing unrelated popup 5 leaves main canvas touch intact");
        logic.onPopupClosed(0, 3020L, sink);
        check(sink.events.equals(List.of("TC:0")) && logic.activeGuestTouchCount() == 0,
            "closing matching popup cancels its active touch");

        /* Max 16 touch slots cap */
        sink.clear();
        for (int i = 0; i < 18; i++) {
            int act = (i == 0) ? WaylandInputLogic.ACTION_DOWN : WaylandInputLogic.ACTION_POINTER_DOWN;
            int[] pids = new int[i + 1];
            int[] tools = new int[i + 1];
            float[] xs = new float[i + 1];
            float[] ys = new float[i + 1];
            for (int j = 0; j <= i; j++) {
                pids[j] = j;
                tools[j] = WaylandInputLogic.TOOL_TYPE_FINGER;
                xs[j] = j * 10f;
                ys[j] = j * 10f;
            }
            logic.onTouchEvent(0, act, i, 4000L + i, i + 1, pids, tools, xs, ys, false, false, false, sink);
        }
        check(logic.activeGuestTouchCount() == WaylandInputLogic.MAX_TOUCH_PTS,
            "active guest touches capped cleanly at MAX_TOUCH_PTS (16)");
    }

    private static void testClearStylusHover() {
        WaylandInputLogic logic = new WaylandInputLogic();
        RecordingSink sink = new RecordingSink();

        /* 1. Clearing active hover updates isStylusHovering() and refreshes lastStylusActiveMs */
        sendHover(logic, sink, 0, WaylandInputLogic.ACTION_HOVER_ENTER, 1000L, 0,
            WaylandInputLogic.TOOL_TYPE_STYLUS, 120f, 140f, false);
        check(logic.isStylusHovering() && !logic.isStylusDown() && logic.lastStylusActiveMs() == 1000L,
            "hover enter activates stylusHovering");
        logic.clearStylusHover(1250L);
        check(!logic.isStylusHovering() && logic.lastStylusActiveMs() == 1250L,
            "clearStylusHover clears hover and refreshes lastStylusActiveMs");
        check(logic.isInPalmCooldown(1400L) && !logic.isInPalmCooldown(1600L),
            "palm cooldown anchored at clearStylusHover timestamp");

        /* 2. Calling clearStylusHover when idle is a no-op */
        logic.clearStylusHover(2000L);
        check(!logic.isStylusHovering() && logic.lastStylusActiveMs() == 1250L,
            "clearStylusHover when not hovering does not touch lastStylusActiveMs");

        /* 3. Unpaired ACTION_BUTTON_PRESS/RELEASE sticks stylusHovering until clearStylusHover clears it */
        sink.clear();
        sendHover(logic, sink, 0, WaylandInputLogic.ACTION_BUTTON_PRESS, 3000L, 0,
            WaylandInputLogic.TOOL_TYPE_STYLUS, 200f, 200f, false);
        sendHover(logic, sink, 0, WaylandInputLogic.ACTION_BUTTON_RELEASE, 3050L, 0,
            WaylandInputLogic.TOOL_TYPE_STYLUS, 200f, 200f, false);
        check(logic.isStylusHovering() && logic.lastStylusActiveMs() == 3050L,
            "unpaired button press/release sets stylusHovering");
        logic.clearStylusHover(3110L);
        check(!logic.isStylusHovering() && logic.lastStylusActiveMs() == 3110L,
            "clearStylusHover unsticks hover after unpaired barrel button release");
        sink.clear();
        sendSingle(logic, sink, 0, WaylandInputLogic.ACTION_DOWN, 3500L, 0,
            WaylandInputLogic.TOOL_TYPE_FINGER, 60f, 70f, false, false, false);
        check(sink.events.equals(List.of("TD:0:0:60,70", "TF:0")),
            "finger touches resume cleanly after clearStylusHover and cooldown");
        sendSingle(logic, sink, 0, WaylandInputLogic.ACTION_UP, 3520L, 0,
            WaylandInputLogic.TOOL_TYPE_FINGER, 60f, 70f, false, false, false);

        /* 4. No-op while stylus tip is down */
        sink.clear();
        sendSingle(logic, sink, 0, WaylandInputLogic.ACTION_DOWN, 4000L, 0,
            WaylandInputLogic.TOOL_TYPE_STYLUS, 100f, 100f, false, true, false);
        check(logic.isStylusDown() && logic.lastStylusActiveMs() == 4000L, "stylus down active");
        logic.clearStylusHover(4500L);
        check(logic.isStylusDown() && !logic.isStylusHovering() && logic.lastStylusActiveMs() == 4000L,
            "clearStylusHover is a no-op while isStylusDown() is true");
    }

    private static void testForceCancelSingleTouchOnHover() {
        WaylandInputLogic logic = new WaylandInputLogic();
        RecordingSink sink = new RecordingSink();

        /* 1. Resting single palm aged 500ms (>= HOVER_CANCEL_PALM_WINDOW_MS) is canceled & suppressed
         *    when forceCancelSingleTouch=true on ACTION_HOVER_ENTER; after HOVER_EXIT, a subsequent
         *    2-finger gesture succeeds with exactly 2 active guest touches even while the palm stays down. */
        sendSingle(logic, sink, 0, WaylandInputLogic.ACTION_DOWN, 1000L, 0,
            WaylandInputLogic.TOOL_TYPE_FINGER, 500f, 500f, false, false, false);
        check(logic.activeGuestTouchCount() == 1 && logic.isActiveGuestTouch(0), "resting palm active at t=1000");

        sink.clear();
        boolean handled = logic.onStylusGenericMotion(0, WaylandInputLogic.ACTION_HOVER_ENTER, 1500L, 1,
            new int[]{ 9 }, new int[]{ WaylandInputLogic.TOOL_TYPE_STYLUS },
            new float[]{ 200f }, new float[]{ 200f }, true, false, true, sink);
        check(handled, "forceCancelSingleTouch hover enter handled");
        check(sink.events.equals(List.of("TC:0", "SH:0->0:idx=0:tk=0:200,200")),
            "forceCancelSingleTouch cancels 500ms resting single touch on hover enter");
        check(logic.activeGuestTouchCount() == 0 && logic.isSuppressed(0),
            "500ms resting palm moved to suppressedPointerIds");

        logic.onStylusGenericMotion(0, WaylandInputLogic.ACTION_HOVER_EXIT, 1550L, 1,
            new int[]{ 9 }, new int[]{ WaylandInputLogic.TOOL_TYPE_STYLUS },
            new float[]{ 200f }, new float[]{ 200f }, true, false, true, sink);
        check(!logic.isStylusHovering(), "hover exited");

        /* Suppressed palm pid=0 remains down while 2 fingers (pid=1, pid=2) join for a pinch (during cooldown) */
        sink.clear();
        logic.onTouchEvent(0, WaylandInputLogic.ACTION_POINTER_DOWN, 1, 1600L, 2,
            new int[]{ 0, 1 },
            new int[]{ WaylandInputLogic.TOOL_TYPE_FINGER, WaylandInputLogic.TOOL_TYPE_FINGER },
            new float[]{ 502f, 100f }, new float[]{ 502f, 100f },
            false, false, false, sink);
        check(sink.events.isEmpty() && logic.hasCooldownHeldTouch() && logic.activeGuestTouchCount() == 0,
            "1st pinch finger held during cooldown while palm pid=0 stays suppressed");

        logic.onTouchEvent(0, WaylandInputLogic.ACTION_POINTER_DOWN, 2, 1615L, 3,
            new int[]{ 0, 1, 2 },
            new int[]{ WaylandInputLogic.TOOL_TYPE_FINGER, WaylandInputLogic.TOOL_TYPE_FINGER, WaylandInputLogic.TOOL_TYPE_FINGER },
            new float[]{ 504f, 105f, 300f }, new float[]{ 504f, 105f, 300f },
            false, false, false, sink);
        check(sink.events.equals(List.of("TD:0:1:105,105", "TD:0:2:300,300", "TF:0")),
            "2-finger gesture breaks cooldown cleanly with only pid=1 and pid=2");
        check(logic.activeGuestTouchCount() == 2 && !logic.isActiveGuestTouch(0)
            && logic.isActiveGuestTouch(1) && logic.isActiveGuestTouch(2) && logic.isSuppressed(0),
            "exactly 2 active guest touches (never 3) while palm pid=0 remains suppressed");

        sink.clear();
        logic.onTouchEvent(0, WaylandInputLogic.ACTION_MOVE, 0, 1630L, 3,
            new int[]{ 0, 1, 2 },
            new int[]{ WaylandInputLogic.TOOL_TYPE_FINGER, WaylandInputLogic.TOOL_TYPE_FINGER, WaylandInputLogic.TOOL_TYPE_FINGER },
            new float[]{ 510f, 95f, 315f }, new float[]{ 510f, 95f, 315f },
            false, false, false, sink);
        check(sink.events.equals(List.of("TM:0:1:95,95", "TM:0:2:315,315", "TF:0")),
            "move emits only the 2 pinch fingers and ignores suppressed palm pid=0");

        sink.clear();
        logic.onTouchEvent(0, WaylandInputLogic.ACTION_POINTER_UP, 2, 1645L, 3,
            new int[]{ 0, 1, 2 },
            new int[]{ WaylandInputLogic.TOOL_TYPE_FINGER, WaylandInputLogic.TOOL_TYPE_FINGER, WaylandInputLogic.TOOL_TYPE_FINGER },
            new float[]{ 510f, 95f, 315f }, new float[]{ 510f, 95f, 315f },
            false, false, false, sink);
        logic.onTouchEvent(0, WaylandInputLogic.ACTION_POINTER_UP, 1, 1655L, 2,
            new int[]{ 0, 1 },
            new int[]{ WaylandInputLogic.TOOL_TYPE_FINGER, WaylandInputLogic.TOOL_TYPE_FINGER },
            new float[]{ 510f, 95f }, new float[]{ 510f, 95f },
            false, false, false, sink);
        check(sink.events.equals(List.of("TU:0:2", "TF:0", "TU:0:1", "TF:0")),
            "2-finger gesture lifts cleanly");
        check(logic.activeGuestTouchCount() == 0 && logic.isSuppressed(0),
            "palm pid=0 still suppressed after 2-finger gesture lifts");

        /* Suppressed palm finally lifts -> silent and cleared */
        sink.clear();
        sendSingle(logic, sink, 0, WaylandInputLogic.ACTION_UP, 1700L, 0,
            WaylandInputLogic.TOOL_TYPE_FINGER, 510f, 510f, false, false, false);
        check(sink.events.isEmpty() && !logic.isSuppressed(0), "suppressed palm lift emits nothing");

        /* 2. forceCancelSingleTouch=true STILL preserves an active 2-finger gesture during hover */
        sink.clear();
        sendSingle(logic, sink, 0, WaylandInputLogic.ACTION_DOWN, 2500L, 0,
            WaylandInputLogic.TOOL_TYPE_FINGER, 100f, 100f, false, false, false);
        logic.onTouchEvent(0, WaylandInputLogic.ACTION_POINTER_DOWN, 1, 2520L, 2,
            new int[]{ 0, 1 },
            new int[]{ WaylandInputLogic.TOOL_TYPE_FINGER, WaylandInputLogic.TOOL_TYPE_FINGER },
            new float[]{ 100f, 300f }, new float[]{ 100f, 300f },
            false, false, false, sink);
        check(logic.activeGuestTouchCount() == 2, "2-finger gesture active before hover");

        sink.clear();
        logic.onStylusGenericMotion(0, WaylandInputLogic.ACTION_HOVER_ENTER, 3020L, 1,
            new int[]{ 9 }, new int[]{ WaylandInputLogic.TOOL_TYPE_STYLUS },
            new float[]{ 200f }, new float[]{ 200f }, true, false, true, sink);
        check(sink.events.equals(List.of("SH:0->0:idx=0:tk=0:200,200")),
            "forceCancelSingleTouch=true preserves active 2-finger gesture on hover enter");
        check(logic.activeGuestTouchCount() == 2, "2-finger gesture count stays 2");

        logic.onTouchEvent(0, WaylandInputLogic.ACTION_POINTER_UP, 1, 3040L, 2,
            new int[]{ 0, 1 },
            new int[]{ WaylandInputLogic.TOOL_TYPE_FINGER, WaylandInputLogic.TOOL_TYPE_FINGER },
            new float[]{ 100f, 300f }, new float[]{ 100f, 300f },
            false, false, false, sink);
        sendSingle(logic, sink, 0, WaylandInputLogic.ACTION_UP, 3050L, 0,
            WaylandInputLogic.TOOL_TYPE_FINGER, 100f, 100f, false, false, false);
        logic.onStylusGenericMotion(0, WaylandInputLogic.ACTION_HOVER_EXIT, 3060L, 1,
            new int[]{ 9 }, new int[]{ WaylandInputLogic.TOOL_TYPE_STYLUS },
            new float[]{ 200f }, new float[]{ 200f }, true, false, true, sink);

        /* 3. Default 11-arg overload (forceCancelSingleTouch=false) preserves 250ms window */
        sink.clear();
        sendSingle(logic, sink, 0, WaylandInputLogic.ACTION_DOWN, 4000L, 0,
            WaylandInputLogic.TOOL_TYPE_FINGER, 120f, 120f, false, false, false);
        sink.clear();
        sendHover(logic, sink, 0, WaylandInputLogic.ACTION_HOVER_ENTER, 4500L, 9,
            WaylandInputLogic.TOOL_TYPE_STYLUS, 200f, 200f, false);
        check(sink.events.equals(List.of("SH:0->0:idx=0:tk=0:200,200")),
            "default overload preserves single touch aged 500ms (>=250ms)");
        check(logic.activeGuestTouchCount() == 1 && !logic.isSuppressed(0),
            "default overload keeps 500ms single touch active");
        sendSingle(logic, sink, 0, WaylandInputLogic.ACTION_UP, 4520L, 0,
            WaylandInputLogic.TOOL_TYPE_FINGER, 120f, 120f, false, false, false);
        sendHover(logic, sink, 0, WaylandInputLogic.ACTION_HOVER_EXIT, 4530L, 9,
            WaylandInputLogic.TOOL_TYPE_STYLUS, 200f, 200f, false);

        sink.clear();
        sendSingle(logic, sink, 0, WaylandInputLogic.ACTION_DOWN, 5000L, 0,
            WaylandInputLogic.TOOL_TYPE_FINGER, 120f, 120f, false, false, false);
        sink.clear();
        sendHover(logic, sink, 0, WaylandInputLogic.ACTION_HOVER_ENTER, 5100L, 9,
            WaylandInputLogic.TOOL_TYPE_STYLUS, 200f, 200f, false);
        check(sink.events.equals(List.of("TC:0", "SH:0->0:idx=0:tk=0:200,200")),
            "default overload still cancels single touch aged 100ms (<250ms)");
        check(logic.activeGuestTouchCount() == 0 && logic.isSuppressed(0),
            "default overload suppresses <250ms single touch");
    }

    private static void testAccessibilityKeyInterceptPolicy() {
        int ALT = WaylandInputLogic.META_ALT_ON;
        int CTRL = WaylandInputLogic.META_CTRL_ON;
        int META = WaylandInputLogic.META_META_ON;

        /* Unfocused or modal overlay open -> never intercept */
        check(!WaylandInputLogic.shouldAccessibilityInterceptKey(61, 0, ALT, false, false, false),
            "unfocused host never intercepts Alt+Tab");
        check(!WaylandInputLogic.shouldAccessibilityInterceptKey(117, 0, META, true, true, false),
            "modal overlay open never intercepts Meta");

        /* Normal typing keys MUST pass through so Android IME works with physical keyboards */
        check(!WaylandInputLogic.shouldAccessibilityInterceptKey(29, 0, 0, true, false, false),
            "letter A passes through to Android IME");
        check(!WaylandInputLogic.shouldAccessibilityInterceptKey(62, 0, 0, true, false, false),
            "Space passes through to Android IME");
        check(!WaylandInputLogic.shouldAccessibilityInterceptKey(62, 0, CTRL, true, false, false),
            "Ctrl+Space passes through to Android IME switcher");
        check(!WaylandInputLogic.shouldAccessibilityInterceptKey(66, 0, 0, true, false, false),
            "Enter passes through when Alt+Tab inactive");
        check(!WaylandInputLogic.shouldAccessibilityInterceptKey(21, 0, 0, true, false, false),
            "DPAD_LEFT passes through when Alt+Tab inactive");
        check(!WaylandInputLogic.shouldAccessibilityInterceptKey(61, 0, 0, true, false, false),
            "bare Tab passes through when Alt not pressed");

        /* OS-stolen shortcuts -> intercept when focused */
        check(WaylandInputLogic.shouldAccessibilityInterceptKey(61, 0, ALT, true, false, false),
            "intercepts Alt+Tab down");
        check(WaylandInputLogic.shouldAccessibilityInterceptKey(61, 1, ALT, true, false, false),
            "intercepts Alt+Tab up");
        check(WaylandInputLogic.shouldAccessibilityInterceptKey(134, 0, ALT, true, false, false),
            "intercepts Alt+F4");
        check(WaylandInputLogic.shouldAccessibilityInterceptKey(111, 0, ALT, true, false, false),
            "intercepts Alt+Esc");
        check(WaylandInputLogic.shouldAccessibilityInterceptKey(117, 0, 0, true, false, false),
            "intercepts Meta Left down");
        check(WaylandInputLogic.shouldAccessibilityInterceptKey(117, 1, 0, true, false, false),
            "intercepts Meta Left up");
        check(WaylandInputLogic.shouldAccessibilityInterceptKey(32, 0, META, true, false, false),
            "intercepts Meta+D chord");

        /* Active Alt+Tab preview captures Alt release + Left/Right + Tab + Enter + Esc */
        check(WaylandInputLogic.shouldAccessibilityInterceptKey(57, 1, 0, true, false, true),
            "intercepts Alt Left up during active Alt+Tab");
        check(WaylandInputLogic.shouldAccessibilityInterceptKey(21, 0, ALT, true, false, true),
            "intercepts DPAD_LEFT during active Alt+Tab");
        check(WaylandInputLogic.shouldAccessibilityInterceptKey(22, 0, ALT, true, false, true),
            "intercepts DPAD_RIGHT during active Alt+Tab");
        check(WaylandInputLogic.shouldAccessibilityInterceptKey(66, 0, ALT, true, false, true),
            "intercepts Enter during active Alt+Tab");
        check(WaylandInputLogic.shouldAccessibilityInterceptKey(111, 0, ALT, true, false, true),
            "intercepts Esc during active Alt+Tab");

        /* Extended scope adds bare Esc + Ctrl+Space while still preserving letter typing for Android IME */
        String EXT = WaylandInputLogic.KEY_INTERCEPT_SCOPE_EXTENDED;
        String ALL = WaylandInputLogic.KEY_INTERCEPT_SCOPE_ALL;
        check(WaylandInputLogic.KEY_INTERCEPT_SCOPE_SHORTCUTS.equals(
            WaylandInputLogic.normalizeKeyInterceptScope("unknown")), "normalizes unknown scope to shortcuts");
        check(EXT.equals(WaylandInputLogic.normalizeKeyInterceptScope("extended")), "keeps extended scope");
        check(ALL.equals(WaylandInputLogic.normalizeKeyInterceptScope("all")), "keeps all scope");
        check(!WaylandInputLogic.shouldAccessibilityInterceptKey(111, 0, 0, true, false, false),
            "shortcuts scope passes bare Esc through");
        check(WaylandInputLogic.shouldAccessibilityInterceptKey(111, 0, 0, true, false, false, EXT),
            "extended scope intercepts bare Esc");
        check(WaylandInputLogic.shouldAccessibilityInterceptKey(62, 0, CTRL, true, false, false, EXT),
            "extended scope intercepts Ctrl+Space");
        check(!WaylandInputLogic.shouldAccessibilityInterceptKey(29, 0, 0, true, false, false, EXT),
            "extended scope still passes letter A to Android IME");
        check(WaylandInputLogic.shouldAccessibilityInterceptKey(29, 0, 0, true, false, false, ALL),
            "all scope intercepts letter A");
        check(!WaylandInputLogic.shouldAccessibilityInterceptKey(24, 0, 0, true, false, false, ALL),
            "all scope still passes Volume Up through");

        /* System hardware / media / navigation keys -> always pass through */
        int[] passthrough = { 0, 3, 4, 24, 25, 26, 27, 79, 85, 86, 87, 88, 126, 127, 164, 187, 220, 221, 223, 224 };
        for (int kc : passthrough) {
            check(!WaylandInputLogic.shouldAccessibilityInterceptKey(kc, 0, META, true, false, true, ALL),
                "passes through system keyCode=" + kc);
        }
        check(!WaylandInputLogic.shouldAccessibilityInterceptKey(61, 2, ALT, true, false, false),
            "ignores non-DOWN/UP action");
    }

    public static void main(String[] args) {
        testNormalZeroLatencyFinger();
        testPalmFirstThenStylusJoins();
        testStylusFirstThenPalmThenStylusLift();
        testIndependentTouchscreenStreamDuringStylus();
        testHoverSuppressionAndRestingPalmCancel();
        testCooldownSolePalmVsTwoFingerBreakout();
        testFlagCanceledAndRawPalmToolType();
        testCrossPopupAndLetterboxAndHoverTransition();
        testLockedStylusToolKindAndLifecycleReset();
        testClearStylusHover();
        testForceCancelSingleTouchOnHover();
        testAccessibilityKeyInterceptPolicy();
        System.out.println("WaylandInputLogicTest: " + passed + " checks passed");
    }
}
