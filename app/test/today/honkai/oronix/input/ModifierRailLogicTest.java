package today.honkai.oronix.input;

import java.util.ArrayList;
import java.util.List;

public final class ModifierRailLogicTest {
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    private static final class RecordingListener implements ModifierRailLogic.Listener {
        final List<Integer> modMasks = new ArrayList<>();
        final List<String> events = new ArrayList<>();
        int visualChanges = 0;

        void clear() {
            modMasks.clear();
            events.clear();
            visualChanges = 0;
        }

        @Override public void onVirtualModifiersChanged(int mask) {
            modMasks.add(mask);
            events.add("MOD:" + mask);
        }
        @Override public void onEscRequested() { events.add("ESC"); }
        @Override public void onUndoRequested() { events.add("UNDO"); }
        @Override public void onRedoRequested() { events.add("REDO"); }
        @Override public void onUnlockRequested() { events.add("UNLOCK"); }
        @Override public void onHapticLock() { events.add("HAPTIC"); }
        @Override public void onVisualStateChanged() { visualChanges++; }
        @Override public void onTrackpadToggleRequested() { events.add("TRACKPAD_TOGGLE"); }
        @Override public void onExternalProjectRequested() { events.add("EXT_PROJECT"); }
    }

    private static void testDefaultsAndEnableDisable() {
        RecordingListener l = new RecordingListener();
        ModifierRailLogic r = new ModifierRailLogic(l);
        check(ModifierRailLogic.MOD_SUPER == 0x40, "MOD_SUPER constant is 0x40");
        check(ModifierRailLogic.MOD_MASK == 0x4D, "MOD_MASK includes Shift|Ctrl|Alt|Super (0x4D)");
        check(ModifierRailLogic.SLOT_SUPER == 4, "SLOT_SUPER index is 4");
        check(ModifierRailLogic.SLOT_COUNT == 5, "SLOT_COUNT includes Ctrl/Shift/Alt/MMB/Super (5)");
        check(!r.isEnabled(), "default enabled is false");
        check(!r.isUserExpanded(), "default userExpanded is false");
        check(!r.isExpanded(), "default expanded is false");
        check(!r.isDockRight(), "default dockRight is false (left edge)");
        check(Math.abs(r.getYFraction() - 0.5f) < 1e-6f, "default yFraction is 0.5f");
        check(!r.isPointerCaptured(), "default pointerCaptured is false");
        check(r.getActiveVirtualModMask() == 0, "default mod mask is 0");
        check(!r.isMmbActive(), "default mmb is off");

        r.setEnabled(true);
        check(r.isEnabled() && !r.isExpanded(), "enabled starts collapsed");
        r.toggleExpanded();
        check(r.isExpanded() && r.isUserExpanded(), "toggleExpanded opens rail");

        r.onSlotDown(ModifierRailLogic.SLOT_CTRL, 100);
        r.onSlotUp(ModifierRailLogic.SLOT_CTRL, 150);
        check(r.getActiveVirtualModMask() == ModifierRailLogic.MOD_CTRL, "ctrl armed");

        l.clear();
        r.setEnabled(false);
        check(!r.isEnabled() && !r.isExpanded(), "disabled collapses rail");
        check(r.getActiveVirtualModMask() == 0, "disabling clears virtual mods");
        check(l.modMasks.size() == 1 && l.modMasks.get(0) == 0, "disabling emits mod mask 0");
    }

    private static void testTapOneshotDoubleTapAndLongPressLock() {
        RecordingListener l = new RecordingListener();
        ModifierRailLogic r = new ModifierRailLogic(l);
        r.setEnabled(true);

        /* Tap OFF -> HOLDING (0ms latency) -> ONESHOT */
        r.onSlotDown(ModifierRailLogic.SLOT_CTRL, 1000);
        check(r.getSlotState(ModifierRailLogic.SLOT_CTRL) == ModifierRailLogic.STATE_HOLDING, "immediate HOLDING on down");
        check(r.getActiveVirtualModMask() == ModifierRailLogic.MOD_CTRL, "0ms mod mask active on down");
        check(l.modMasks.size() == 1 && l.modMasks.get(0) == ModifierRailLogic.MOD_CTRL, "emitted MOD_CTRL");

        r.onSlotUp(ModifierRailLogic.SLOT_CTRL, 1060);
        check(r.getSlotState(ModifierRailLogic.SLOT_CTRL) == ModifierRailLogic.STATE_ONESHOT, "tap promotes to ONESHOT");
        check(l.modMasks.size() == 1, "no redundant mod emit on HOLDING->ONESHOT");

        /* Double-tap within window -> LOCKED + haptic */
        l.clear();
        r.onSlotDown(ModifierRailLogic.SLOT_CTRL, 1200);
        r.onSlotUp(ModifierRailLogic.SLOT_CTRL, 1250);
        check(r.getSlotState(ModifierRailLogic.SLOT_CTRL) == ModifierRailLogic.STATE_LOCKED, "double tap locks slot");
        check(l.events.contains("HAPTIC"), "double tap triggers haptic");
        check(l.modMasks.isEmpty(), "double tap keeps wire mod active without glitch");

        /* Tap LOCKED -> OFF */
        l.clear();
        r.onSlotDown(ModifierRailLogic.SLOT_CTRL, 1600);
        r.onSlotUp(ModifierRailLogic.SLOT_CTRL, 1640);
        check(r.getSlotState(ModifierRailLogic.SLOT_CTRL) == ModifierRailLogic.STATE_OFF, "tap locked turns OFF");
        check(l.modMasks.size() == 1 && l.modMasks.get(0) == 0, "unlocking emits 0");

        /* Slow second tap on ONESHOT cancels to OFF */
        r.onSlotDown(ModifierRailLogic.SLOT_ALT, 2000);
        r.onSlotUp(ModifierRailLogic.SLOT_ALT, 2040);
        check(r.getSlotState(ModifierRailLogic.SLOT_ALT) == ModifierRailLogic.STATE_ONESHOT, "alt oneshot");
        r.onSlotDown(ModifierRailLogic.SLOT_ALT, 3000);
        r.onSlotUp(ModifierRailLogic.SLOT_ALT, 3050);
        check(r.getSlotState(ModifierRailLogic.SLOT_ALT) == ModifierRailLogic.STATE_OFF, "slow second tap cancels ONESHOT");

        /* Long press 450ms -> LOCKED + haptic, stays LOCKED on up */
        l.clear();
        r.onSlotDown(ModifierRailLogic.SLOT_SHIFT, 4000);
        r.onSlotLongPress(ModifierRailLogic.SLOT_SHIFT);
        check(r.getSlotState(ModifierRailLogic.SLOT_SHIFT) == ModifierRailLogic.STATE_LOCKED, "long press locks");
        check(l.events.contains("HAPTIC"), "long press triggers haptic");
        r.onSlotUp(ModifierRailLogic.SLOT_SHIFT, 4600);
        check(r.getSlotState(ModifierRailLogic.SLOT_SHIFT) == ModifierRailLogic.STATE_LOCKED, "long-pressed stays LOCKED on up");
        check(r.getActiveVirtualModMask() == ModifierRailLogic.MOD_SHIFT, "shift remains depressed");
    }

    private static void testHoldChordAndSlowChordDemotion() {
        RecordingListener l = new RecordingListener();
        ModifierRailLogic r = new ModifierRailLogic(l);
        r.setEnabled(true);

        /* Normal hold + canvas action -> OFF on release (never leaks to ONESHOT) */
        r.onSlotDown(ModifierRailLogic.SLOT_SHIFT, 100);
        r.onCanvasActionStarted();
        r.onCanvasActionEnded();
        check(r.getSlotState(ModifierRailLogic.SLOT_SHIFT) == ModifierRailLogic.STATE_HOLDING, "still holding while thumb down");
        r.onSlotUp(ModifierRailLogic.SLOT_SHIFT, 300);
        check(r.getSlotState(ModifierRailLogic.SLOT_SHIFT) == ModifierRailLogic.STATE_OFF, "acted hold releases to OFF, not ONESHOT");
        check(r.getActiveVirtualModMask() == 0, "mask cleared");

        /* Slow-chord protection: hold >= 450ms -> LOCKED, then canvas action starts BEFORE thumb lifts -> demotes to HOLDING -> OFF on up */
        l.clear();
        r.onSlotDown(ModifierRailLogic.SLOT_SHIFT, 1000);
        r.onSlotLongPress(ModifierRailLogic.SLOT_SHIFT);
        check(r.getSlotState(ModifierRailLogic.SLOT_SHIFT) == ModifierRailLogic.STATE_LOCKED, "temporarily locked at 450ms");
        l.clear();
        r.onCanvasActionStarted();
        check(r.getSlotState(ModifierRailLogic.SLOT_SHIFT) == ModifierRailLogic.STATE_HOLDING, "slow-chord demotes back to HOLDING");
        check(l.modMasks.isEmpty(), "demotion does not drop wire mod");
        check(l.visualChanges > 0, "demotion updates visuals");
        r.onCanvasActionEnded();
        r.onSlotUp(ModifierRailLogic.SLOT_SHIFT, 1800);
        check(r.getSlotState(ModifierRailLogic.SLOT_SHIFT) == ModifierRailLogic.STATE_OFF, "slow-chord releases to OFF on thumb up");
        check(r.getActiveVirtualModMask() == 0, "mask cleared after slow-chord");

        /* Long press suppressed when canvas action already active */
        r.onCanvasActionStarted();
        r.onSlotDown(ModifierRailLogic.SLOT_CTRL, 2000);
        l.clear();
        r.onSlotLongPress(ModifierRailLogic.SLOT_CTRL);
        check(r.getSlotState(ModifierRailLogic.SLOT_CTRL) == ModifierRailLogic.STATE_HOLDING, "no lock while canvas action active");
        check(!l.events.contains("HAPTIC"), "no haptic when long press ignored");
        r.onSlotUp(ModifierRailLogic.SLOT_CTRL, 2500);
        check(r.getSlotState(ModifierRailLogic.SLOT_CTRL) == ModifierRailLogic.STATE_OFF, "ctrl off");
        r.onCanvasActionEnded();
    }

    private static void testHoldChordWithNonModifierKey() {
        RecordingListener l = new RecordingListener();
        ModifierRailLogic r = new ModifierRailLogic(l);
        r.setEnabled(true);

        /* Short hold (<450ms) + soft/physical key completed -> stays HOLDING while down, releases to OFF (never ONESHOT) */
        l.clear();
        r.onSlotDown(ModifierRailLogic.SLOT_CTRL, 100);
        check(r.getSlotState(ModifierRailLogic.SLOT_CTRL) == ModifierRailLogic.STATE_HOLDING, "short hold starts HOLDING");
        l.clear();
        r.onNonModifierKeyCompleted();
        check(r.getSlotState(ModifierRailLogic.SLOT_CTRL) == ModifierRailLogic.STATE_HOLDING,
            "still HOLDING while thumb remains down");
        check(r.getActiveVirtualModMask() == ModifierRailLogic.MOD_CTRL, "wire Ctrl remains active while held");
        check(l.modMasks.isEmpty(), "no wire drop during key chord");
        /* Long press timer firing after key already acted during hold must NOT promote to LOCKED */
        r.onSlotLongPress(ModifierRailLogic.SLOT_CTRL);
        check(r.getSlotState(ModifierRailLogic.SLOT_CTRL) == ModifierRailLogic.STATE_HOLDING,
            "long press suppressed after key acted during hold");
        check(!l.events.contains("HAPTIC"), "no haptic lock after key acted during hold");
        r.onSlotUp(ModifierRailLogic.SLOT_CTRL, 300);
        check(r.getSlotState(ModifierRailLogic.SLOT_CTRL) == ModifierRailLogic.STATE_OFF,
            "short hold + key releases cleanly to OFF (not stuck ONESHOT)");
        check(r.getActiveVirtualModMask() == 0, "Ctrl mask cleared on release");
        check(l.modMasks.size() == 1 && l.modMasks.get(0) == 0, "release emits 0 mask");

        /* Long hold (>=450ms -> temporarily LOCKED) + key completed before release -> demotes to HOLDING -> OFF on up */
        l.clear();
        r.onSlotDown(ModifierRailLogic.SLOT_CTRL, 1000);
        r.onSlotLongPress(ModifierRailLogic.SLOT_CTRL);
        check(r.getSlotState(ModifierRailLogic.SLOT_CTRL) == ModifierRailLogic.STATE_LOCKED,
            "long hold temporarily LOCKED before key");
        l.clear();
        r.onNonModifierKeyCompleted();
        check(r.getSlotState(ModifierRailLogic.SLOT_CTRL) == ModifierRailLogic.STATE_HOLDING,
            "key during long hold demotes LOCKED back to HOLDING");
        check(r.getActiveVirtualModMask() == ModifierRailLogic.MOD_CTRL, "demotion keeps wire Ctrl active");
        check(l.modMasks.isEmpty(), "demotion does not glitch wire mask");
        check(l.visualChanges > 0, "demotion notifies visual state change");
        r.onSlotUp(ModifierRailLogic.SLOT_CTRL, 1700);
        check(r.getSlotState(ModifierRailLogic.SLOT_CTRL) == ModifierRailLogic.STATE_OFF,
            "long hold + key releases cleanly to OFF (not stuck LOCKED)");
        check(r.getActiveVirtualModMask() == 0, "Ctrl mask cleared after slow-chord key release");
        check(l.modMasks.size() == 1 && l.modMasks.get(0) == 0, "slow-chord release emits 0 mask");

        /* Mixed: held Ctrl + oneshot Shift + held MMB + key completed */
        r.onSlotDown(ModifierRailLogic.SLOT_SHIFT, 2000);
        r.onSlotUp(ModifierRailLogic.SLOT_SHIFT, 2030);
        r.onSlotDown(ModifierRailLogic.SLOT_CTRL, 2050);
        r.onSlotDown(ModifierRailLogic.SLOT_MMB, 2060);
        l.clear();
        r.onNonModifierKeyCompleted();
        check(r.getSlotState(ModifierRailLogic.SLOT_SHIFT) == ModifierRailLogic.STATE_OFF,
            "key consumes oneshot Shift");
        check(r.getSlotState(ModifierRailLogic.SLOT_CTRL) == ModifierRailLogic.STATE_HOLDING,
            "held Ctrl stays HOLDING");
        check(r.getSlotState(ModifierRailLogic.SLOT_MMB) == ModifierRailLogic.STATE_HOLDING,
            "held MMB unaffected");
        check(l.modMasks.size() == 1 && l.modMasks.get(0) == ModifierRailLogic.MOD_CTRL,
            "wire drops only Shift, keeping held Ctrl");
        r.onSlotUp(ModifierRailLogic.SLOT_CTRL, 2200);
        r.onSlotUp(ModifierRailLogic.SLOT_MMB, 2210);
        check(r.getSlotState(ModifierRailLogic.SLOT_CTRL) == ModifierRailLogic.STATE_OFF,
            "held Ctrl releases to OFF");
        check(r.getSlotState(ModifierRailLogic.SLOT_MMB) == ModifierRailLogic.STATE_ONESHOT,
            "MMB not marked acted by keyboard key -> promotes to ONESHOT on tap release");

        /* Already-released LOCKED Ctrl still survives onNonModifierKeyCompleted */
        r.resetAll(true);
        r.onSlotDown(ModifierRailLogic.SLOT_CTRL, 3000);
        r.onSlotLongPress(ModifierRailLogic.SLOT_CTRL);
        r.onSlotUp(ModifierRailLogic.SLOT_CTRL, 3500);
        l.clear();
        r.onNonModifierKeyCompleted();
        check(r.getSlotState(ModifierRailLogic.SLOT_CTRL) == ModifierRailLogic.STATE_LOCKED,
            "already-released LOCKED Ctrl survives key completion");
        check(l.modMasks.isEmpty() && l.visualChanges == 0, "released LOCKED Ctrl emits no changes");
    }

    private static void testComboNonConsumptionAndCanvasCancel() {
        RecordingListener l = new RecordingListener();
        ModifierRailLogic r = new ModifierRailLogic(l);
        r.setEnabled(true);

        /* Tap Shift then tap MMB -> both remain ONESHOT (rail taps never consume each other) */
        r.onSlotDown(ModifierRailLogic.SLOT_SHIFT, 100);
        r.onSlotUp(ModifierRailLogic.SLOT_SHIFT, 130);
        r.onSlotDown(ModifierRailLogic.SLOT_MMB, 200);
        r.onSlotUp(ModifierRailLogic.SLOT_MMB, 230);
        check(r.getSlotState(ModifierRailLogic.SLOT_SHIFT) == ModifierRailLogic.STATE_ONESHOT, "Shift stays ONESHOT");
        check(r.getSlotState(ModifierRailLogic.SLOT_MMB) == ModifierRailLogic.STATE_ONESHOT, "MMB is ONESHOT");
        check(r.isMmbActive() && r.getActiveVirtualModMask() == ModifierRailLogic.MOD_SHIFT, "Shift+MMB both active");

        /* Palm cancel on canvas does NOT consume ONESHOT slots */
        r.onCanvasActionStarted();
        r.onCanvasActionCancelled();
        check(r.getActiveCanvasActions() == 0, "canvas actions back to 0");
        check(r.getSlotState(ModifierRailLogic.SLOT_SHIFT) == ModifierRailLogic.STATE_ONESHOT, "palm cancel preserves Shift ONESHOT");
        check(r.getSlotState(ModifierRailLogic.SLOT_MMB) == ModifierRailLogic.STATE_ONESHOT, "palm cancel preserves MMB ONESHOT");

        /* Non-modifier key consumes Shift ONESHOT, does NOT consume MMB ONESHOT */
        r.onNonModifierKeyCompleted();
        check(r.getSlotState(ModifierRailLogic.SLOT_SHIFT) == ModifierRailLogic.STATE_OFF, "key consumes Shift ONESHOT");
        check(r.getSlotState(ModifierRailLogic.SLOT_MMB) == ModifierRailLogic.STATE_ONESHOT, "key does NOT consume MMB");

        /* Arm Shift again, complete real canvas action -> consumes both Shift and MMB, leaves LOCKED Ctrl intact */
        r.onSlotDown(ModifierRailLogic.SLOT_CTRL, 400);
        r.onSlotLongPress(ModifierRailLogic.SLOT_CTRL);
        r.onSlotUp(ModifierRailLogic.SLOT_CTRL, 900);
        r.onSlotDown(ModifierRailLogic.SLOT_SHIFT, 1000);
        r.onSlotUp(ModifierRailLogic.SLOT_SHIFT, 1030);
        check(r.getSlotState(ModifierRailLogic.SLOT_CTRL) == ModifierRailLogic.STATE_LOCKED, "Ctrl locked");

        r.onCanvasActionStarted();
        r.onCanvasActionEnded();
        check(r.getSlotState(ModifierRailLogic.SLOT_SHIFT) == ModifierRailLogic.STATE_OFF, "canvas end consumes Shift");
        check(r.getSlotState(ModifierRailLogic.SLOT_MMB) == ModifierRailLogic.STATE_OFF, "canvas end consumes MMB");
        check(r.getSlotState(ModifierRailLogic.SLOT_CTRL) == ModifierRailLogic.STATE_LOCKED, "canvas end preserves LOCKED Ctrl");
    }

    private static void testStylusNearCancelPromotion() {
        RecordingListener l = new RecordingListener();
        ModifierRailLogic r = new ModifierRailLogic(l);
        r.setEnabled(true);

        /* Separate InputDevice stylus cancels held rail button -> promote to ONESHOT */
        r.onSlotDown(ModifierRailLogic.SLOT_ALT, 100);
        check(r.getSlotState(ModifierRailLogic.SLOT_ALT) == ModifierRailLogic.STATE_HOLDING, "Alt holding");
        l.clear();
        r.onSlotCancel(ModifierRailLogic.SLOT_ALT, 180, true);
        check(r.getSlotState(ModifierRailLogic.SLOT_ALT) == ModifierRailLogic.STATE_ONESHOT, "stylusNear cancel promotes HOLDING to ONESHOT");
        check(r.getActiveVirtualModMask() == ModifierRailLogic.MOD_ALT, "Alt stays active on wire");
        check(l.modMasks.isEmpty(), "no wire drop during promotion");

        /* Normal stylus stroke then consumes the promoted ONESHOT */
        r.onCanvasActionStarted();
        r.onCanvasActionEnded();
        check(r.getSlotState(ModifierRailLogic.SLOT_ALT) == ModifierRailLogic.STATE_OFF, "stylus stroke consumes promoted ONESHOT");

        /* Non-stylus cancel restores previous state */
        r.onSlotDown(ModifierRailLogic.SLOT_SHIFT, 300);
        r.onSlotCancel(ModifierRailLogic.SLOT_SHIFT, 340, false);
        check(r.getSlotState(ModifierRailLogic.SLOT_SHIFT) == ModifierRailLogic.STATE_OFF, "non-stylus cancel restores OFF");

        /* Non-stylus cancel on already-ONESHOT restores ONESHOT */
        r.onSlotDown(ModifierRailLogic.SLOT_SHIFT, 400);
        r.onSlotUp(ModifierRailLogic.SLOT_SHIFT, 420);
        r.onSlotDown(ModifierRailLogic.SLOT_SHIFT, 900);
        r.onSlotCancel(ModifierRailLogic.SLOT_SHIFT, 920, false);
        check(r.getSlotState(ModifierRailLogic.SLOT_SHIFT) == ModifierRailLogic.STATE_ONESHOT, "cancel restores prev ONESHOT");

        /* Cancel after actedDuringHold clears to OFF even if stylusNear */
        r.onSlotDown(ModifierRailLogic.SLOT_CTRL, 1000);
        r.onCanvasActionStarted();
        r.onSlotCancel(ModifierRailLogic.SLOT_CTRL, 1100, true);
        check(r.getSlotState(ModifierRailLogic.SLOT_CTRL) == ModifierRailLogic.STATE_OFF, "acted hold cancel goes to OFF");
        r.onCanvasActionEnded();
    }

    private static void testInstantKeysAndUndoRedo() {
        RecordingListener l = new RecordingListener();
        ModifierRailLogic r = new ModifierRailLogic(l);
        r.setEnabled(true);

        /* Esc tap consumes ONESHOT keyboard mods but keeps LOCKED and MMB */
        r.onSlotDown(ModifierRailLogic.SLOT_CTRL, 100);
        r.onSlotUp(ModifierRailLogic.SLOT_CTRL, 120);
        r.onSlotDown(ModifierRailLogic.SLOT_MMB, 140);
        r.onSlotUp(ModifierRailLogic.SLOT_MMB, 160);
        l.clear();
        r.onEscTap();
        check(r.getSlotState(ModifierRailLogic.SLOT_CTRL) == ModifierRailLogic.STATE_OFF, "Esc consumes ONESHOT Ctrl");
        check(r.getSlotState(ModifierRailLogic.SLOT_MMB) == ModifierRailLogic.STATE_ONESHOT, "Esc preserves MMB");
        check(l.events.contains("ESC"), "Esc callback fired");

        /* Undo tap fires UNDO */
        l.clear();
        r.onUndoDown();
        r.onUndoUp();
        check(l.events.size() == 1 && "UNDO".equals(l.events.get(0)), "short tap fires UNDO");

        /* Undo long-press fires REDO and suppresses UNDO on release */
        l.clear();
        r.onUndoDown();
        r.onUndoLongPress();
        check(l.events.contains("REDO") && l.events.contains("HAPTIC"), "long press fires REDO + haptic");
        l.clear();
        r.onUndoUp();
        check(l.events.isEmpty(), "release after long press does NOT fire UNDO");

        /* Undo cancel suppresses UNDO */
        l.clear();
        r.onUndoDown();
        r.onUndoCancel();
        r.onUndoUp();
        check(l.events.isEmpty(), "cancelled undo emits nothing");

        /* Unlock tap */
        l.clear();
        r.onUnlockTap();
        check(l.events.size() == 1 && "UNLOCK".equals(l.events.get(0)), "unlock tap fires UNLOCK");
    }

    private static void testSilentVsActiveResetAndPointerCapture() {
        RecordingListener l = new RecordingListener();
        ModifierRailLogic r = new ModifierRailLogic(l);
        r.setEnabled(true);
        r.setUserExpanded(true);
        check(r.isExpanded(), "expanded before capture");

        /* Pointer capture auto-collapses while preserving userExpanded */
        r.setPointerCaptured(true);
        check(!r.isExpanded() && r.isUserExpanded() && r.isPointerCaptured(), "pointer capture collapses rail");
        r.setPointerCaptured(false);
        check(r.isExpanded(), "releasing pointer capture restores expanded rail");

        /* Silent reset (focus loss): clears local state with ZERO virtual mod callbacks */
        r.onSlotDown(ModifierRailLogic.SLOT_ALT, 100);
        r.onSlotUp(ModifierRailLogic.SLOT_ALT, 130);
        r.onSlotDown(ModifierRailLogic.SLOT_MMB, 140);
        r.onSlotUp(ModifierRailLogic.SLOT_MMB, 160);
        l.clear();
        r.resetAll(false);
        check(r.getActiveVirtualModMask() == 0 && !r.isMmbActive(), "silent reset clears all slots");
        check(l.modMasks.isEmpty(), "silent reset emits ZERO mod callbacks");

        /* Active reset (surface destroyed / disabled): emits 0 if non-zero, no-op if already 0 */
        r.onSlotDown(ModifierRailLogic.SLOT_CTRL, 200);
        r.onSlotUp(ModifierRailLogic.SLOT_CTRL, 230);
        l.clear();
        r.resetAll(true);
        check(r.getActiveVirtualModMask() == 0, "active reset clears ctrl");
        check(l.modMasks.size() == 1 && l.modMasks.get(0) == 0, "active reset emits 0");
        l.clear();
        r.resetAll(true);
        check(l.modMasks.isEmpty(), "active reset when already 0 emits nothing");
    }

    private static void testOnFocusLostPreservesReleasedLocks() {
        RecordingListener l = new RecordingListener();
        ModifierRailLogic r = new ModifierRailLogic(l);
        r.setEnabled(true);

        /* Ctrl: already-released LOCKED (survives onFocusLost) */
        r.onSlotDown(ModifierRailLogic.SLOT_CTRL, 100);
        r.onSlotLongPress(ModifierRailLogic.SLOT_CTRL);
        r.onSlotUp(ModifierRailLogic.SLOT_CTRL, 600);
        check(r.getSlotState(ModifierRailLogic.SLOT_CTRL) == ModifierRailLogic.STATE_LOCKED, "Ctrl locked and released");

        /* Shift: ONESHOT (cleared by onFocusLost) */
        r.onSlotDown(ModifierRailLogic.SLOT_SHIFT, 700);
        r.onSlotUp(ModifierRailLogic.SLOT_SHIFT, 740);
        check(r.getSlotState(ModifierRailLogic.SLOT_SHIFT) == ModifierRailLogic.STATE_ONESHOT, "Shift oneshot");

        /* Alt: HOLDING with finger down (cleared by onFocusLost) */
        r.onSlotDown(ModifierRailLogic.SLOT_ALT, 800);
        check(r.getSlotState(ModifierRailLogic.SLOT_ALT) == ModifierRailLogic.STATE_HOLDING, "Alt holding");

        /* MMB: LOCKED by current press with finger STILL down (cleared by onFocusLost) */
        r.onSlotDown(ModifierRailLogic.SLOT_MMB, 900);
        r.onSlotLongPress(ModifierRailLogic.SLOT_MMB);
        check(r.getSlotState(ModifierRailLogic.SLOT_MMB) == ModifierRailLogic.STATE_LOCKED, "MMB locked while finger down");

        l.clear();
        r.onFocusLost();
        check(l.modMasks.isEmpty(), "onFocusLost emits ZERO virtual modifier callbacks");
        check(l.visualChanges == 1, "onFocusLost fires visual change once when slots cleared");
        check(r.getSlotState(ModifierRailLogic.SLOT_CTRL) == ModifierRailLogic.STATE_LOCKED,
            "onFocusLost preserves already-released LOCKED Ctrl");
        check(r.getSlotState(ModifierRailLogic.SLOT_SHIFT) == ModifierRailLogic.STATE_OFF,
            "onFocusLost clears ONESHOT Shift");
        check(r.getSlotState(ModifierRailLogic.SLOT_ALT) == ModifierRailLogic.STATE_OFF,
            "onFocusLost clears HOLDING Alt");
        check(r.getSlotState(ModifierRailLogic.SLOT_MMB) == ModifierRailLogic.STATE_OFF,
            "onFocusLost clears LOCKED-by-current-press MMB");
        check(r.getActiveVirtualModMask() == ModifierRailLogic.MOD_CTRL,
            "active mask retains surviving LOCKED Ctrl for refocus re-sync");

        /* Second onFocusLost when only already-released LOCKED Ctrl remains: no-op visual */
        l.clear();
        r.onFocusLost();
        check(l.modMasks.isEmpty() && l.visualChanges == 0,
            "idempotent onFocusLost emits neither mod nor visual callbacks");

        /* After refocus re-sync, unlocking Ctrl emits 0 (proves lastVirtModMask stayed MOD_CTRL) */
        l.clear();
        r.onSlotDown(ModifierRailLogic.SLOT_CTRL, 2000);
        r.onSlotUp(ModifierRailLogic.SLOT_CTRL, 2050);
        check(r.getSlotState(ModifierRailLogic.SLOT_CTRL) == ModifierRailLogic.STATE_OFF, "Ctrl unlocked cleanly");
        check(l.modMasks.size() == 1 && l.modMasks.get(0) == 0, "unlocking Ctrl after onFocusLost emits 0");

        /* Already-released LOCKED MMB survives onFocusLost, but resetAll(false) clears all LOCKED slots */
        r.onSlotDown(ModifierRailLogic.SLOT_CTRL, 2100);
        r.onSlotLongPress(ModifierRailLogic.SLOT_CTRL);
        r.onSlotUp(ModifierRailLogic.SLOT_CTRL, 2600);
        r.onSlotDown(ModifierRailLogic.SLOT_MMB, 2700);
        r.onSlotLongPress(ModifierRailLogic.SLOT_MMB);
        r.onSlotUp(ModifierRailLogic.SLOT_MMB, 3200);
        /* Touch down on already-locked Ctrl then lose focus -> finger cleared, lock preserved */
        r.onSlotDown(ModifierRailLogic.SLOT_CTRL, 3300);
        l.clear();
        r.onFocusLost();
        check(l.modMasks.isEmpty() && l.visualChanges == 1, "finger cleared triggers visual change, zero mod cb");
        check(r.getSlotState(ModifierRailLogic.SLOT_CTRL) == ModifierRailLogic.STATE_LOCKED
            && r.getSlotState(ModifierRailLogic.SLOT_MMB) == ModifierRailLogic.STATE_LOCKED,
            "both released LOCKED slots survive onFocusLost");

        /* Contrast with resetAll(false): wipes even already-released LOCKED slots silently */
        l.clear();
        r.resetAll(false);
        check(l.modMasks.isEmpty() && l.visualChanges == 1, "resetAll(false) clears silently with visual change");
        check(r.getSlotState(ModifierRailLogic.SLOT_CTRL) == ModifierRailLogic.STATE_OFF
            && r.getSlotState(ModifierRailLogic.SLOT_MMB) == ModifierRailLogic.STATE_OFF
            && r.getActiveVirtualModMask() == 0,
            "resetAll(false) wipes LOCKED slots");
    }

    private static void testTrackpadModeAndToggle() {
        RecordingListener l = new RecordingListener();
        ModifierRailLogic r = new ModifierRailLogic(l);
        check(!r.isTrackpadMode(), "default trackpadMode is false");

        l.clear();
        r.setTrackpadMode(true);
        check(r.isTrackpadMode(), "setTrackpadMode(true) enables flag");
        check(l.visualChanges == 1, "setTrackpadMode fires visual change");

        l.clear();
        r.setTrackpadMode(true);
        check(l.visualChanges == 0, "idempotent setTrackpadMode emits no visual change");

        /* Tap pad button fires listener request without mutating local state or consuming armed mods */
        r.setEnabled(true);
        r.onSlotDown(ModifierRailLogic.SLOT_CTRL, 100);
        r.onSlotUp(ModifierRailLogic.SLOT_CTRL, 120);
        l.clear();
        r.onTrackpadToggleTap();
        check(l.events.size() == 1 && "TRACKPAD_TOGGLE".equals(l.events.get(0)),
            "onTrackpadToggleTap notifies listener");
        check(r.isTrackpadMode(), "onTrackpadToggleTap delegates state flip to listener");
        check(r.getSlotState(ModifierRailLogic.SLOT_CTRL) == ModifierRailLogic.STATE_ONESHOT,
            "onTrackpadToggleTap preserves armed oneshot modifier");

        /* onFocusLost and resetAll preserve persistent trackpadMode preference */
        r.onFocusLost();
        check(r.isTrackpadMode(), "onFocusLost preserves trackpadMode");
        r.resetAll(false);
        check(r.isTrackpadMode(), "resetAll preserves trackpadMode");

        r.setTrackpadMode(false);
        check(!r.isTrackpadMode(), "setTrackpadMode(false) disables flag");
    }

    private static void testSuperSlotRedoAndExternalProject() {
        RecordingListener l = new RecordingListener();
        ModifierRailLogic r = new ModifierRailLogic(l);
        r.setEnabled(true);

        /* SLOT_SUPER maps to MOD_SUPER */
        check(ModifierRailLogic.modBitForSlot(ModifierRailLogic.SLOT_SUPER) == ModifierRailLogic.MOD_SUPER,
            "modBitForSlot(SLOT_SUPER) == MOD_SUPER");

        /* Tap Super -> HOLDING (0ms) -> ONESHOT, emits MOD_SUPER */
        l.clear();
        r.onSlotDown(ModifierRailLogic.SLOT_SUPER, 1000);
        check(r.getSlotState(ModifierRailLogic.SLOT_SUPER) == ModifierRailLogic.STATE_HOLDING, "Super holding on down");
        check(r.getActiveVirtualModMask() == ModifierRailLogic.MOD_SUPER, "Super active mask is MOD_SUPER");
        check(l.modMasks.size() == 1 && l.modMasks.get(0) == ModifierRailLogic.MOD_SUPER, "Super down emits MOD_SUPER");
        r.onSlotUp(ModifierRailLogic.SLOT_SUPER, 1040);
        check(r.getSlotState(ModifierRailLogic.SLOT_SUPER) == ModifierRailLogic.STATE_ONESHOT, "Super tap -> ONESHOT");

        /* Non-modifier key consumes SLOT_SUPER ONESHOT, while keeping SLOT_MMB ONESHOT intact */
        r.onSlotDown(ModifierRailLogic.SLOT_MMB, 1100);
        r.onSlotUp(ModifierRailLogic.SLOT_MMB, 1130);
        l.clear();
        r.onNonModifierKeyCompleted();
        check(r.getSlotState(ModifierRailLogic.SLOT_SUPER) == ModifierRailLogic.STATE_OFF, "key consumes Super ONESHOT");
        check(r.getSlotState(ModifierRailLogic.SLOT_MMB) == ModifierRailLogic.STATE_ONESHOT, "key preserves MMB ONESHOT");
        check(r.getActiveVirtualModMask() == 0 && l.modMasks.size() == 1 && l.modMasks.get(0) == 0,
            "Super cleared emits 0 mask");

        /* Long-press Super -> LOCKED, survives onNonModifierKeyCompleted & onFocusLost */
        l.clear();
        r.onSlotDown(ModifierRailLogic.SLOT_SUPER, 2000);
        r.onSlotLongPress(ModifierRailLogic.SLOT_SUPER);
        check(r.getSlotState(ModifierRailLogic.SLOT_SUPER) == ModifierRailLogic.STATE_LOCKED, "Super long-press locks");
        check(l.events.contains("HAPTIC"), "Super lock triggers haptic");
        r.onSlotUp(ModifierRailLogic.SLOT_SUPER, 2500);
        r.onNonModifierKeyCompleted();
        check(r.getSlotState(ModifierRailLogic.SLOT_SUPER) == ModifierRailLogic.STATE_LOCKED,
            "LOCKED Super survives non-modifier key");
        check(r.getActiveVirtualModMask() == ModifierRailLogic.MOD_SUPER, "LOCKED Super keeps MOD_SUPER");
        r.onFocusLost();
        check(r.getSlotState(ModifierRailLogic.SLOT_SUPER) == ModifierRailLogic.STATE_LOCKED,
            "released LOCKED Super survives onFocusLost");
        r.resetAll(true);
        check(r.getSlotState(ModifierRailLogic.SLOT_SUPER) == ModifierRailLogic.STATE_OFF
            && r.getActiveVirtualModMask() == 0, "resetAll clears Super lock");

        /* onRedoTap consumes ONESHOT keyboard modifiers (incl. Super) and fires REDO, preserving MMB */
        r.onSlotDown(ModifierRailLogic.SLOT_SUPER, 3000);
        r.onSlotUp(ModifierRailLogic.SLOT_SUPER, 3040);
        r.onSlotDown(ModifierRailLogic.SLOT_MMB, 3100);
        r.onSlotUp(ModifierRailLogic.SLOT_MMB, 3140);
        l.clear();
        r.onRedoTap();
        check(r.getSlotState(ModifierRailLogic.SLOT_SUPER) == ModifierRailLogic.STATE_OFF, "onRedoTap consumes Super ONESHOT");
        check(r.getSlotState(ModifierRailLogic.SLOT_MMB) == ModifierRailLogic.STATE_ONESHOT, "onRedoTap preserves MMB ONESHOT");
        check(l.events.contains("REDO"), "onRedoTap fires REDO");

        /* externalDisplayAvailable & onExternalProjectTap */
        check(!r.isExternalDisplayAvailable(), "default externalDisplayAvailable is false");
        l.clear();
        r.setExternalDisplayAvailable(true);
        check(r.isExternalDisplayAvailable(), "setExternalDisplayAvailable(true) sets flag");
        check(l.visualChanges == 1, "setExternalDisplayAvailable fires visual change");
        l.clear();
        r.setExternalDisplayAvailable(true);
        check(l.visualChanges == 0, "idempotent setExternalDisplayAvailable is no-op");

        r.onSlotDown(ModifierRailLogic.SLOT_CTRL, 4000);
        r.onSlotUp(ModifierRailLogic.SLOT_CTRL, 4030);
        l.clear();
        r.onExternalProjectTap();
        check(l.events.size() == 1 && "EXT_PROJECT".equals(l.events.get(0)), "onExternalProjectTap fires callback");
        check(r.getSlotState(ModifierRailLogic.SLOT_CTRL) == ModifierRailLogic.STATE_ONESHOT,
            "onExternalProjectTap preserves armed modifier");

        r.onFocusLost();
        check(r.isExternalDisplayAvailable(), "onFocusLost preserves externalDisplayAvailable");
        r.resetAll(false);
        check(r.isExternalDisplayAvailable(), "resetAll preserves externalDisplayAvailable");
        r.setExternalDisplayAvailable(false);
        check(!r.isExternalDisplayAvailable(), "setExternalDisplayAvailable(false) clears flag");
    }

    public static void main(String[] args) {
        testDefaultsAndEnableDisable();
        testTapOneshotDoubleTapAndLongPressLock();
        testHoldChordAndSlowChordDemotion();
        testHoldChordWithNonModifierKey();
        testComboNonConsumptionAndCanvasCancel();
        testStylusNearCancelPromotion();
        testInstantKeysAndUndoRedo();
        testSilentVsActiveResetAndPointerCapture();
        testOnFocusLostPreservesReleasedLocks();
        testTrackpadModeAndToggle();
        testSuperSlotRedoAndExternalProject();
        System.out.println("ModifierRailLogicTest: " + passed + " checks passed");
    }
}
