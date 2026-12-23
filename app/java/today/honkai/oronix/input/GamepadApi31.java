package today.honkai.oronix.input;

import android.os.CombinedVibration;
import android.os.VibrationEffect;
import android.os.VibratorManager;
import android.view.InputDevice;

/**
 * Isolated API 31+ dual-motor gamepad vibration helper.
 *
 * Oronix compiles with javac --release 11 + d8 --min-api 29 without R8 API outlining,
 * so ALL API 31+ classes (VibratorManager, CombinedVibration, InputDevice.getVibratorManager)
 * live strictly in this class and are only called under Build.VERSION.SDK_INT >= 31 guards.
 */
public final class GamepadApi31 {
    private GamepadApi31() {}

    public static int motorCount(InputDevice dev) {
        if (dev == null) return 0;
        try {
            VibratorManager vm = dev.getVibratorManager();
            if (vm == null) return 0;
            int[] ids = vm.getVibratorIds();
            return ids != null ? ids.length : 0;
        } catch (Throwable ignored) {
            return 0;
        }
    }

    public static void vibrate(InputDevice dev, int strongAmp, int weakAmp, int durationMs) {
        if (dev == null) return;
        int s = Math.max(0, Math.min(255, strongAmp));
        int w = Math.max(0, Math.min(255, weakAmp));
        if (s <= 0 && w <= 0) {
            cancel(dev);
            return;
        }
        int dur = GamepadLogic.clampRumbleDurationMs(durationMs);
        try {
            VibratorManager vm = dev.getVibratorManager();
            if (vm == null) return;
            int[] ids = vm.getVibratorIds();
            if (ids == null || ids.length == 0) return;

            if (ids.length >= 2) {
                /* VibrationEffect.createOneShot throws IllegalArgumentException when amplitude == 0.
                 * Only attach motors whose amplitude is strictly > 0. */
                CombinedVibration.ParallelCombination combo = CombinedVibration.startParallel();
                if (s > 0) {
                    combo.addVibrator(ids[0], VibrationEffect.createOneShot(dur, s));
                }
                if (w > 0) {
                    combo.addVibrator(ids[1], VibrationEffect.createOneShot(dur, w));
                }
                vm.vibrate(combo.combine());
            } else {
                int amp = Math.max(s, w);
                if (amp <= 0) {
                    vm.cancel();
                    return;
                }
                CombinedVibration cv = CombinedVibration.startParallel()
                    .addVibrator(ids[0], VibrationEffect.createOneShot(dur, amp))
                    .combine();
                vm.vibrate(cv);
            }
        } catch (Throwable ignored) {}
    }

    public static void cancel(InputDevice dev) {
        if (dev == null) return;
        try {
            VibratorManager vm = dev.getVibratorManager();
            if (vm != null) vm.cancel();
        } catch (Throwable ignored) {}
    }
}
