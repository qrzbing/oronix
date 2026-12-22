package today.honkai.oronix;

import java.util.Locale;

/**
 * Pure-JVM external display resolution policy, display selection, physical metrics
 * sanitization, and window projection routing logic.
 * Frozen compile-contract stub; implemented in full by S2-2.
 */
final class ExternalDisplayLogic {
    static final String MODE_AUTO      = "auto";
    static final String MODE_NATIVE_1X = "native_1x";
    static final String MODE_NATIVE_2X = "native_2x";
    static final String MODE_1080P_FIT = "1080p_fit";
    static final String MODE_720P_FIT  = "720p_fit";
    static final String DEFAULT_MODE   = MODE_AUTO;

    static final String[] RES_MODES = {
        MODE_AUTO, MODE_NATIVE_1X, MODE_NATIVE_2X, MODE_1080P_FIT, MODE_720P_FIT
    };

    static final class DisplaySpec {
        final int displayId;
        final String name;
        final int physW;
        final int physH;
        final float refreshHz;
        final float density;
        final float xdpi;
        final float ydpi;
        final boolean presentation;
        final boolean valid;
        final boolean isPrivate;

        DisplaySpec(int displayId, String name, int physW, int physH, float refreshHz,
                    float density, float xdpi, float ydpi,
                    boolean presentation, boolean valid, boolean isPrivate) {
            this.displayId = displayId;
            this.name = name != null ? name : "";
            this.physW = physW;
            this.physH = physH;
            this.refreshHz = refreshHz;
            this.density = density;
            this.xdpi = xdpi;
            this.ydpi = ydpi;
            this.presentation = presentation;
            this.valid = valid;
            this.isPrivate = isPrivate;
        }

        String shortLabel() {
            int hz = Math.round(refreshHz > 0f ? refreshHz : 60f);
            if (!name.isEmpty()) {
                return name + " (" + physW + "×" + physH + " · " + hz + "Hz)";
            }
            return physW + "×" + physH + " · " + hz + "Hz";
        }
    }

    static final class ExternalViewport {
        final int viewW;
        final int viewH;
        final int virtW;
        final int virtH;
        final int scale120;
        final boolean fillParent;

        ExternalViewport(int viewW, int viewH, int virtW, int virtH, int scale120, boolean fillParent) {
            this.viewW = viewW;
            this.viewH = viewH;
            this.virtW = virtW;
            this.virtH = virtH;
            this.scale120 = scale120 > 0 ? scale120 : 120;
            this.fillParent = fillParent;
        }

        int effectivePhysW() { return (virtW > 0 && virtH > 0) ? virtW : viewW; }
        int effectivePhysH() { return (virtW > 0 && virtH > 0) ? virtH : viewH; }

        int logicalW() {
            int pw = effectivePhysW();
            return pw > 0 ? Math.max(1, (int) (((long) pw * 120L + scale120 / 2L) / scale120)) : 0;
        }

        int logicalH() {
            int ph = effectivePhysH();
            return ph > 0 ? Math.max(1, (int) (((long) ph * 120L + scale120 / 2L) / scale120)) : 0;
        }

        float dispPxPerLogicalPx() {
            float scale = Math.max(120, scale120) / 120.0f;
            float stretch = (virtW > 0 && viewW > 0) ? ((float) viewW / (float) virtW) : 1.0f;
            return Math.max(0.5f, scale * stretch);
        }
    }

    static String normalizeResMode(String raw) {
        if (raw == null) return DEFAULT_MODE;
        String s = raw.trim().toLowerCase(Locale.US);
        switch (s) {
            case MODE_NATIVE_1X: return MODE_NATIVE_1X;
            case MODE_NATIVE_2X: return MODE_NATIVE_2X;
            case MODE_1080P_FIT: return MODE_1080P_FIT;
            case MODE_720P_FIT:  return MODE_720P_FIT;
            case MODE_AUTO:
            default:             return MODE_AUTO;
        }
    }

    static ExternalViewport computeExternalViewport(String mode, int physW, int physH) {
        return new ExternalViewport(Math.max(0, physW), Math.max(0, physH), 0, 0, 120, true);
    }

    private ExternalDisplayLogic() {}
}
