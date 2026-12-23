package today.honkai.oronix.input;

import java.util.Locale;
import today.honkai.oronix.display.ExternalDisplayLogic;

/**
 * Pure-JVM graphics tablet mode policy, dock-aware active area geometry,
 * aspect-preserving coordinate mapping, and stylus telemetry sanitization.
 * Zero android.* / org.json.* / I18n / S imports and zero per-event heap allocations
 * on the coordinate-mapping hot path.
 */
public final class GraphicsTabletLogic {
    static final String MODE_OFF      = "off";
    static final String MODE_HYBRID   = "hybrid";
    static final String MODE_PEN_ONLY = "pen_only";
    public static final String DEFAULT_MODE  = MODE_HYBRID;
    public static final String[] MODES = {
        MODE_HYBRID, MODE_PEN_ONLY, MODE_OFF
    };

    static final String CURSOR_AUTO          = "auto";
    static final String CURSOR_RETICLE       = "reticle";
    public static final String DEFAULT_CURSOR_STYLE = CURSOR_AUTO;
    public static final String[] CURSOR_STYLES = {
        CURSOR_AUTO, CURSOR_RETICLE
    };

    static final float MIN_AREA_SCALE     = 0.35f;
    static final float MAX_AREA_SCALE     = 1.0f;
    public static final float DEFAULT_AREA_SCALE = 1.0f;
    public static final float[] AREA_SCALE_PRESETS = {
        1.0f, 0.75f, 0.50f
    };

    public static final boolean DEFAULT_FORCE_PROPORTIONS    = true;
    public static final boolean DEFAULT_LEFT_HANDED          = false;
    public static final boolean DEFAULT_HIDE_DOCK_IN_PEN_ONLY = true;

    private GraphicsTabletLogic() {}

    static final class ActiveRect {
        float left;
        float top;
        float right;
        float bottom;
        boolean valid;

        float width() {
            return valid ? Math.max(0f, right - left) : 0f;
        }

        float height() {
            return valid ? Math.max(0f, bottom - top) : 0f;
        }

        boolean contains(float x, float y) {
            return valid && x >= left && x <= right && y >= top && y <= bottom;
        }

        void reset() {
            left = 0f;
            top = 0f;
            right = 0f;
            bottom = 0f;
            valid = false;
        }
    }

    public static String normalizeMode(String raw) {
        if (raw == null) return DEFAULT_MODE;
        String s = raw.trim().toLowerCase(Locale.US);
        switch (s) {
            case MODE_OFF:      return MODE_OFF;
            case MODE_PEN_ONLY: return MODE_PEN_ONLY;
            case MODE_HYBRID:
            default:            return DEFAULT_MODE;
        }
    }

    public static String normalizeCursorStyle(String raw) {
        if (raw == null) return DEFAULT_CURSOR_STYLE;
        String s = raw.trim().toLowerCase(Locale.US);
        return CURSOR_RETICLE.equals(s) ? CURSOR_RETICLE : CURSOR_AUTO;
    }

    public static int cursorStyleToNativeInt(String style) {
        return CURSOR_RETICLE.equals(normalizeCursorStyle(style)) ? 1 : 0;
    }

    public static float clampAreaScale(float scale) {
        if (!Float.isFinite(scale)) return DEFAULT_AREA_SCALE;
        if (scale < MIN_AREA_SCALE) return MIN_AREA_SCALE;
        if (scale > MAX_AREA_SCALE) return MAX_AREA_SCALE;
        return scale;
    }

    static int areaScalePercent(float scale) {
        return Math.round(clampAreaScale(scale) * 100f);
    }

    static boolean shouldShowTabletControls(boolean hwStylusDetected, boolean stylusEverSeen,
                                            String configuredMode) {
        return hwStylusDetected || stylusEverSeen || MODE_PEN_ONLY.equals(normalizeMode(configuredMode));
    }

    static String resolveEffectiveMode(String configuredMode, boolean penOnlyLocked,
                                       boolean stylusAvailable) {
        if (penOnlyLocked) return MODE_PEN_ONLY;
        if (!stylusAvailable) return MODE_OFF;
        return normalizeMode(configuredMode);
    }

    public static boolean isTabletInputActive(String effectiveMode) {
        if (effectiveMode == null) return false;
        String s = effectiveMode.trim().toLowerCase(Locale.US);
        return MODE_HYBRID.equals(s) || MODE_PEN_ONLY.equals(s);
    }

    public static boolean isPenOnlyMode(String effectiveMode) {
        if (effectiveMode == null) return false;
        return MODE_PEN_ONLY.equals(effectiveMode.trim().toLowerCase(Locale.US));
    }

    static boolean shouldHideDock(String effectiveMode, boolean hideDockInPenOnly) {
        return hideDockInPenOnly && isPenOnlyMode(effectiveMode);
    }

    static void computePadInsetsForDock(String dockPos, int dockClearancePx, boolean dockVisible,
                                        int edgeMarginPx, int[] outLTRB) {
        if (outLTRB == null || outLTRB.length < 4) return;
        int base = Math.max(0, edgeMarginPx);
        int left = base;
        int top = base;
        int right = base;
        int bottom = base;
        if (dockVisible && dockClearancePx > 0) {
            int sum = (int) Math.min((long) Integer.MAX_VALUE, (long) base + (long) dockClearancePx);
            String pos = ExternalDisplayLogic.normalizeDockPos(dockPos);
            switch (pos) {
                case ExternalDisplayLogic.DOCK_POS_TOP:
                    top = sum;
                    break;
                case ExternalDisplayLogic.DOCK_POS_LEFT:
                    left = sum;
                    break;
                case ExternalDisplayLogic.DOCK_POS_RIGHT:
                    right = sum;
                    break;
                case ExternalDisplayLogic.DOCK_POS_BOTTOM:
                default:
                    bottom = sum;
                    break;
            }
        }
        outLTRB[0] = left;
        outLTRB[1] = top;
        outLTRB[2] = right;
        outLTRB[3] = bottom;
    }

    static boolean computeActiveRect(int padW, int padH,
                                     int insetL, int insetT, int insetR, int insetB,
                                     int extW, int extH,
                                     boolean forceProportions, float areaScale,
                                     ActiveRect out) {
        if (out == null) return false;
        if (padW <= 0 || padH <= 0 || extW <= 0 || extH <= 0) {
            out.reset();
            return false;
        }
        double usableL = Math.max(0, insetL);
        double usableT = Math.max(0, insetT);
        double usableR = (double) padW - Math.max(0, insetR);
        double usableB = (double) padH - Math.max(0, insetB);
        double usableW = usableR - usableL;
        double usableH = usableB - usableT;
        if (usableW <= 1.0 || usableH <= 1.0) {
            out.reset();
            return false;
        }

        double baseW = usableW;
        double baseH = usableH;
        if (forceProportions) {
            double extAspect = (double) extW / (double) extH;
            double padAspect = usableW / usableH;
            if (padAspect > extAspect) {
                baseH = usableH;
                baseW = usableH * extAspect;
            } else {
                baseW = usableW;
                baseH = usableW / extAspect;
            }
        }

        double scale = clampAreaScale(areaScale);
        double halfW = (baseW * scale) * 0.5;
        double halfH = (baseH * scale) * 0.5;
        double cx = usableL + usableW * 0.5;
        double cy = usableT + usableH * 0.5;

        float l = (float) (cx - halfW);
        float t = (float) (cy - halfH);
        float r = (float) (cx + halfW);
        float b = (float) (cy + halfH);
        if (!Float.isFinite(l) || !Float.isFinite(t) || !Float.isFinite(r) || !Float.isFinite(b)
                || r <= l || b <= t) {
            out.reset();
            return false;
        }

        out.left = l;
        out.top = t;
        out.right = r;
        out.bottom = b;
        out.valid = true;
        return true;
    }

    static boolean mapPadToExternal(float padX, float padY, ActiveRect rect,
                                    int extW, int extH, boolean leftHanded,
                                    float[] outExtXY) {
        if (rect == null || !rect.valid || extW <= 0 || extH <= 0
                || outExtXY == null || outExtXY.length < 2
                || !Float.isFinite(padX) || !Float.isFinite(padY)) {
            return false;
        }
        float rw = rect.width();
        float rh = rect.height();
        if (!Float.isFinite(rect.left) || !Float.isFinite(rect.top)
                || !Float.isFinite(rw) || !Float.isFinite(rh) || rw <= 0f || rh <= 0f) {
            return false;
        }

        float u = (padX - rect.left) / rw;
        float v = (padY - rect.top) / rh;
        boolean inside = (u >= 0f && u <= 1f && v >= 0f && v <= 1f);
        if (u < 0f) u = 0f; else if (u > 1f) u = 1f;
        if (v < 0f) v = 0f; else if (v > 1f) v = 1f;
        if (leftHanded) {
            u = 1f - u;
            v = 1f - v;
        }

        outExtXY[0] = u * Math.max(0f, extW - 1f);
        outExtXY[1] = v * Math.max(0f, extH - 1f);
        return inside;
    }

    static boolean mapExternalToPad(float extX, float extY, ActiveRect rect,
                                    int extW, int extH, boolean leftHanded,
                                    float[] outPadXY) {
        if (rect == null || !rect.valid || extW <= 0 || extH <= 0
                || outPadXY == null || outPadXY.length < 2
                || !Float.isFinite(extX) || !Float.isFinite(extY)) {
            return false;
        }
        float rw = rect.width();
        float rh = rect.height();
        if (!Float.isFinite(rect.left) || !Float.isFinite(rect.top)
                || !Float.isFinite(rw) || !Float.isFinite(rh) || rw <= 0f || rh <= 0f) {
            return false;
        }

        float u;
        boolean insideX;
        if (extW == 1) {
            insideX = (extX == 0f);
            u = 0.5f;
        } else {
            u = extX / (extW - 1f);
            insideX = (u >= 0f && u <= 1f);
            if (u < 0f) u = 0f; else if (u > 1f) u = 1f;
        }

        float v;
        boolean insideY;
        if (extH == 1) {
            insideY = (extY == 0f);
            v = 0.5f;
        } else {
            v = extY / (extH - 1f);
            insideY = (v >= 0f && v <= 1f);
            if (v < 0f) v = 0f; else if (v > 1f) v = 1f;
        }

        if (leftHanded) {
            u = 1f - u;
            v = 1f - v;
        }

        outPadXY[0] = rect.left + u * rw;
        outPadXY[1] = rect.top + v * rh;
        return insideX && insideY;
    }

    static void adjustTiltForLeftHanded(boolean leftHanded, float[] tiltXY) {
        if (tiltXY == null || tiltXY.length < 2) return;
        float tx = Float.isFinite(tiltXY[0]) ? tiltXY[0] : 0f;
        float ty = Float.isFinite(tiltXY[1]) ? tiltXY[1] : 0f;
        if (leftHanded) {
            tx = (tx == 0f) ? 0f : -tx;
            ty = (ty == 0f) ? 0f : -ty;
        } else {
            if (tx == 0f) tx = 0f;
            if (ty == 0f) ty = 0f;
        }
        tiltXY[0] = tx;
        tiltXY[1] = ty;
    }

    /**
     * Converts Android stylus spherical tilt (AXIS_TILT in [0, pi/2], AXIS_ORIENTATION in [-pi, pi]
     * clockwise from screen-up -Y) into Wayland zwp_tablet_tool_v2 planar tilt angles (degrees in
     * [-90, 90], positive when tool top tilts toward +X right / +Y down).
     */
    static void stylusTiltToDeg(float tiltRad, float orientRad, float[] outXY) {
        if (outXY == null || outXY.length < 2) return;
        if (Float.isNaN(tiltRad) || Float.isInfinite(tiltRad) || tiltRad <= 0f) {
            outXY[0] = 0f;
            outXY[1] = 0f;
            return;
        }
        double t = Math.min((double) tiltRad, Math.PI * 0.5);
        double o = (Float.isNaN(orientRad) || Float.isInfinite(orientRad)) ? 0.0 : (double) orientRad;
        double sinT = Math.sin(t);
        double cosT = Math.cos(t);
        double tx = Math.toDegrees(Math.atan2(sinT * Math.sin(o), cosT));
        double ty = Math.toDegrees(Math.atan2(-sinT * Math.cos(o), cosT));
        outXY[0] = (float) Math.max(-90.0, Math.min(90.0, tx));
        outXY[1] = (float) Math.max(-90.0, Math.min(90.0, ty));
    }

    static float sanitizePressure(float rawPressure) {
        if (!Float.isFinite(rawPressure) || rawPressure <= 0f) return 0f;
        if (rawPressure >= 1f) return 1f;
        return rawPressure;
    }

    static float normalizeHoverDistance(float rawDistance, float axisMax) {
        if (!Float.isFinite(rawDistance) || rawDistance <= 0f) return 0f;
        float norm = (Float.isFinite(axisMax) && axisMax > 1.0f) ? (rawDistance / axisMax) : rawDistance;
        if (!Float.isFinite(norm) || norm <= 0f) return 0f;
        if (norm >= 1f) return 1f;
        return norm;
    }

    static boolean isWithinActiveMargin(float padX, float padY, ActiveRect rect, float tolerancePx) {
        if (rect == null || !rect.valid || !Float.isFinite(padX) || !Float.isFinite(padY)) {
            return false;
        }
        if (!Float.isFinite(rect.left) || !Float.isFinite(rect.top)
                || !Float.isFinite(rect.right) || !Float.isFinite(rect.bottom)) {
            return false;
        }
        float tol = (Float.isFinite(tolerancePx) && tolerancePx > 0f) ? tolerancePx : 0f;
        return padX >= rect.left - tol && padX <= rect.right + tol
            && padY >= rect.top - tol && padY <= rect.bottom + tol;
    }
}
