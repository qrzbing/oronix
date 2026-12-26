package today.honkai.oronix.input;

import java.util.Locale;
import today.honkai.oronix.display.ExternalDisplayLogic;
/**
 * Pure-JVM IME mode resolution, Qt/SDL3/hardware-keyboard IME heuristics,
 * tap-near-IME-cursor geometry, ASCII-to-evdev mapping, and non-ASCII detection.
 */
public final class ImePolicyLogic {
    public static final String IME_MODE_RESIZE = "resize";
    public static final String IME_MODE_OVERLAY = "overlay";

    public static final String HW_KBD_IME_WIN_OFF = "off";
    public static final String HW_KBD_IME_WIN_MANUAL = "manual";
    public static final String HW_KBD_IME_WIN_AUTO = "auto";
    public static final String DEFAULT_HW_KBD_IME_WIN = HW_KBD_IME_WIN_OFF;

    public static final String IME_DISMISS_LATCH = "latch";
    public static final String IME_DISMISS_AUTO_RESET = "auto_reset";
    public static final String DEFAULT_IME_DISMISS_POLICY = IME_DISMISS_LATCH;

    public static final String AUTO_POPUP_ON = "on";
    public static final String AUTO_POPUP_OFF = "off";

    public static final int DEBUG_IME_API_NATIVE = 0;
    public static final int DEBUG_IME_API_29 = 29;
    public static final int DEBUG_IME_API_30 = 30;
    public static final int DEBUG_IME_API_32 = 32;

    public static int normalizeDebugImeApiSim(int raw) {
        if (raw == DEBUG_IME_API_29 || raw == DEBUG_IME_API_30 || raw == DEBUG_IME_API_32) {
            return raw;
        }
        return DEBUG_IME_API_NATIVE;
    }

    /** Guest window IME protocol & focus state (Dimension D2). */
    public enum GuestTarget {
        NONE,
        WL_TEXT_ACTIVE,
        WL_TEXT_SUPPRESSED,
        WL_TEXT_IDLE,
        WL_NO_PROTOCOL,
        X11_XTEST,
        X11_EXT_XIM;

        public boolean isProtocolEditor() {
            return this == WL_TEXT_ACTIVE || this == WL_TEXT_SUPPRESSED || this == X11_EXT_XIM;
        }
    }

    /** Android L1 InputConnection channel binding state (Dimension D4a). */
    public enum BindingState {
        UNBOUND,
        BOUND_WAYLAND,
        BOUND_X11_XIM,
        BOUND_X11_XTEST,
        BOUND_RAW_ASCII;

        public boolean isBound() {
            return this != UNBOUND;
        }
    }

    /** Android L2 IME visual window intent (Dimension D4b). */
    public enum SoftUiIntent {
        HIDE,
        PASSIVE,
        SHOW
    }

    /** Floating single-screen IME button presentation state. */
    public enum FloatingBtnState {
        HIDDEN,
        INACTIVE,
        ACTIVE
    }

    /** Explicit user override latch (Dimension D5). */
    public enum UserOverride {
        AUTO,
        FORCE_ON,
        FORCE_OFF
    }

    /** Effective resolved IME configuration after Global -> Display -> Per-App inheritance. */
    public static final class EffectiveImeConfig {
        public final String layoutMode;
        public final boolean autoPopup;
        public final String hwKbdMode;
        public final String hwKbdSoftUi;
        public final String dismissPolicy;

        public EffectiveImeConfig(String layoutMode, boolean autoPopup,
                                  String hwKbdMode, String hwKbdSoftUi, String dismissPolicy) {
            this.layoutMode = normalizeImeMode(layoutMode);
            this.autoPopup = autoPopup;
            this.hwKbdMode = ExternalDisplayLogic.normalizeHwKbdMode(hwKbdMode);
            this.hwKbdSoftUi = normalizeHwKbdImeWindowMode(hwKbdSoftUi);
            this.dismissPolicy = normalizeDismissPolicy(dismissPolicy);
        }

        public boolean isAndroidImeHwKbd() {
            return ExternalDisplayLogic.HW_KBD_ANDROID_IME.equals(hwKbdMode);
        }

        public boolean isLayoutOverlay() {
            return IME_MODE_OVERLAY.equals(layoutMode);
        }
    }

    /** Deterministic output of the orthogonal IME state machine. */
    public static final class ImeDecision {
        public final BindingState binding;
        public final SoftUiIntent softUi;
        public final FloatingBtnState floatingBtn;
        public final boolean layoutOverlay;

        public ImeDecision(BindingState binding, SoftUiIntent softUi,
                           FloatingBtnState floatingBtn, boolean layoutOverlay) {
            this.binding = binding;
            this.softUi = binding == BindingState.UNBOUND ? SoftUiIntent.HIDE : softUi;
            this.floatingBtn = floatingBtn;
            this.layoutOverlay = layoutOverlay;
        }
    }

    /** Pure-JVM 2D rectangle in view pixel coordinates (used by IME visual debug overlay). */
    public static final class RectBox {
        public final float left;
        public final float top;
        public final float right;
        public final float bottom;

        public RectBox(float left, float top, float right, float bottom) {
            this.left = left;
            this.top = top;
            this.right = right;
            this.bottom = bottom;
        }
    }

    /** Pure-JVM diagnostic snapshot rendered by the Debug HUD and IME visual overlay. */
    public static final class ImeDebugSnapshot {
        public final int winId;
        public final GuestTarget target;
        public final UserOverride override;
        public final BindingState binding;
        public final SoftUiIntent softUi;
        public final boolean hwKeyboardActive;
        public final EffectiveImeConfig config;
        public final boolean insetsVisible;
        public final int composingLen;
        public final int surrLen;
        public final int surrCursor;
        public final int surrAnchor;
        public final boolean cursorMonitorActive;
        public final boolean hasCursor;
        public final int rawCurX;
        public final int rawCurY;
        public final int rawCurW;
        public final int rawCurH;
        public final CursorAnchorRect mappedAnchor;
        public final RectBox mappedCursorBox;
        public final RectBox tapZone;
        public final int effectiveApiLevel;

        public ImeDebugSnapshot(int winId, GuestTarget target, UserOverride override,
                                BindingState binding, SoftUiIntent softUi,
                                boolean hwKeyboardActive, EffectiveImeConfig config,
                                boolean insetsVisible, int composingLen,
                                int surrLen, int surrCursor, int surrAnchor,
                                boolean cursorMonitorActive, boolean hasCursor,
                                int rawCurX, int rawCurY, int rawCurW, int rawCurH,
                                CursorAnchorRect mappedAnchor, RectBox mappedCursorBox,
                                RectBox tapZone) {
            this(winId, target, override, binding, softUi, hwKeyboardActive, config,
                insetsVisible, composingLen, surrLen, surrCursor, surrAnchor,
                cursorMonitorActive, hasCursor, rawCurX, rawCurY, rawCurW, rawCurH,
                mappedAnchor, mappedCursorBox, tapZone, 0);
        }

        public ImeDebugSnapshot(int winId, GuestTarget target, UserOverride override,
                                BindingState binding, SoftUiIntent softUi,
                                boolean hwKeyboardActive, EffectiveImeConfig config,
                                boolean insetsVisible, int composingLen,
                                int surrLen, int surrCursor, int surrAnchor,
                                boolean cursorMonitorActive, boolean hasCursor,
                                int rawCurX, int rawCurY, int rawCurW, int rawCurH,
                                CursorAnchorRect mappedAnchor, RectBox mappedCursorBox,
                                RectBox tapZone, int effectiveApiLevel) {
            this.winId = winId;
            this.target = target != null ? target : GuestTarget.NONE;
            this.override = override != null ? override : UserOverride.AUTO;
            this.binding = binding != null ? binding : BindingState.UNBOUND;
            this.softUi = softUi != null ? softUi : SoftUiIntent.HIDE;
            this.hwKeyboardActive = hwKeyboardActive;
            this.config = config;
            this.insetsVisible = insetsVisible;
            this.composingLen = Math.max(0, composingLen);
            this.surrLen = Math.max(0, surrLen);
            this.surrCursor = surrCursor;
            this.surrAnchor = surrAnchor;
            this.cursorMonitorActive = cursorMonitorActive;
            this.hasCursor = hasCursor;
            this.rawCurX = rawCurX;
            this.rawCurY = rawCurY;
            this.rawCurW = rawCurW;
            this.rawCurH = rawCurH;
            this.mappedAnchor = mappedAnchor;
            this.mappedCursorBox = mappedCursorBox;
            this.tapZone = tapZone;
            this.effectiveApiLevel = effectiveApiLevel;
        }

        public String formatHudText() {
            StringBuilder sb = new StringBuilder(160);
            sb.append("IME ").append(shortTarget(target));
            if (winId > 0) sb.append(" #").append(winId);
            sb.append(" · HW:").append(hwKeyboardActive ? "Y" : "N");
            if (config != null) {
                sb.append('(')
                  .append(config.isAndroidImeHwKbd() ? "ime" : "dir")
                  .append('/').append(HW_KBD_IME_WIN_OFF.equals(config.hwKbdSoftUi) ? "pass" : config.hwKbdSoftUi)
                  .append('/').append(IME_DISMISS_LATCH.equals(config.dismissPolicy) ? "latch" : "reset")
                  .append(')');
            }
            sb.append('\n');
            sb.append("OVR:").append(override.name())
              .append(" · L1:").append(shortBinding(binding))
              .append(" · L2:").append(softUi.name())
              .append("(ins=").append(insetsVisible ? '1' : '0').append(')');
            if (effectiveApiLevel > 0) {
                sb.append(" · API:").append(effectiveApiLevel);
            }
            sb.append('\n');
            if (hasCursor) {
                sb.append("CUR:(").append(rawCurX).append(',').append(rawCurY)
                  .append(' ').append(rawCurW).append('x').append(rawCurH).append(')');
                if (mappedAnchor != null) {
                    sb.append(mappedAnchor.visible ? " VIS" : " OFF");
                }
            } else {
                sb.append("CUR:none");
            }
            sb.append(" · MON:").append(cursorMonitorActive ? '1' : '0')
              .append(" · PRE:").append(composingLen)
              .append(" · SURR:").append(surrLen);
            if (surrLen > 0) {
                sb.append('(').append(surrCursor).append(':').append(surrAnchor).append(')');
            }
            return sb.toString();
        }

        public String formatOverlayBadge() {
            StringBuilder sb = new StringBuilder(64);
            sb.append(shortTarget(target))
              .append(" · L1:").append(shortBinding(binding))
              .append(" · ").append(override.name());
            if (hasCursor) {
                sb.append(" (").append(rawCurX).append(',').append(rawCurY)
                  .append(' ').append(rawCurW).append('x').append(rawCurH).append(')');
            }
            return sb.toString();
        }

        private static String shortTarget(GuestTarget t) {
            switch (t) {
                case WL_TEXT_ACTIVE: return "WL_ACT";
                case WL_TEXT_SUPPRESSED: return "WL_SUP";
                case WL_TEXT_IDLE: return "WL_IDLE";
                case WL_NO_PROTOCOL: return "WL_RAW";
                case X11_XTEST: return "X11_XT";
                case X11_EXT_XIM: return "X11_XIM";
                case NONE:
                default: return "NONE";
            }
        }

        private static String shortBinding(BindingState b) {
            switch (b) {
                case BOUND_WAYLAND: return "WL";
                case BOUND_X11_XIM: return "XIM";
                case BOUND_X11_XTEST: return "X11";
                case BOUND_RAW_ASCII: return "RAW";
                case UNBOUND:
                default: return "OFF";
            }
        }
    }

    public static final int EVDEV_BACKSPACE = 14;
    public static final int EVDEV_ENTER = 28;
    public static final int EVDEV_DELETE = 111;
    private static final int SHIFT_FLAG = 0x100;
    private static final int NON_SHIFT_VIRT_MODS =
        ModifierRailLogic.MOD_CTRL | ModifierRailLogic.MOD_ALT | ModifierRailLogic.MOD_SUPER;

    /** Result of evaluating soft-IME setComposingText / commitText against active virtual modifiers. */
    public static final class SoftImeAction {
        public enum Kind {
            PASS_THROUGH,
            SWALLOW,
            SEND_KEY,
            COMMIT_DELTA
        }

        public static final SoftImeAction PASS =
            new SoftImeAction(Kind.PASS_THROUGH, 0, false, "", null, false);
        public static final SoftImeAction SWALLOW_CLEAR =
            new SoftImeAction(Kind.SWALLOW, 0, false, "", null, false);

        public final Kind kind;
        public final int evdev;
        public final boolean shift;
        public final String nextSuppressedComposing;
        /** Non-null when stripping an already-intercepted composing prefix (PASS_THROUGH on commitText or COMMIT_DELTA on setComposingText). */
        public final String effectiveText;
        public final boolean scheduleRestart;

        private SoftImeAction(Kind kind, int evdev, boolean shift,
                              String nextSuppressedComposing, String effectiveText,
                              boolean scheduleRestart) {
            this.kind = kind;
            this.evdev = evdev;
            this.shift = shift;
            this.nextSuppressedComposing = nextSuppressedComposing != null ? nextSuppressedComposing : "";
            this.effectiveText = effectiveText;
            this.scheduleRestart = scheduleRestart;
        }

        static SoftImeAction passThroughWithText(String effectiveText) {
            return new SoftImeAction(Kind.PASS_THROUGH, 0, false, "", effectiveText, false);
        }

        static SoftImeAction swallow(String nextSuppressedComposing, boolean scheduleRestart) {
            if ((nextSuppressedComposing == null || nextSuppressedComposing.isEmpty()) && !scheduleRestart) {
                return SWALLOW_CLEAR;
            }
            return new SoftImeAction(Kind.SWALLOW, 0, false, nextSuppressedComposing, null, scheduleRestart);
        }

        static SoftImeAction sendKey(int evdev, boolean shift,
                                     String nextSuppressedComposing, boolean scheduleRestart) {
            return new SoftImeAction(Kind.SEND_KEY, evdev, shift, nextSuppressedComposing, null, scheduleRestart);
        }

        static SoftImeAction commitDelta(String effectiveText, String nextSuppressedComposing,
                                         boolean scheduleRestart) {
            return new SoftImeAction(Kind.COMMIT_DELTA, 0, false,
                nextSuppressedComposing, effectiveText, scheduleRestart);
        }
    }

    private static final short[] ASCII_EVDEV = new short[128];
    static {
        mapKeyRow(2, "1234567890-=", "!@#$%^&*()_+");
        mapKeyRow(16, "qwertyuiop[]", "QWERTYUIOP{}");
        mapKeyRow(30, "asdfghjkl;'", "ASDFGHJKL:\"");
        mapKeyRow(41, "`", "~");
        mapKeyRow(43, "\\", "|");
        mapKeyRow(44, "zxcvbnm,./", "ZXCVBNM<>?");
        ASCII_EVDEV['\b'] = 14;
        ASCII_EVDEV['\t'] = 15;
        ASCII_EVDEV['\n'] = 28;
        ASCII_EVDEV['\r'] = 28;
        ASCII_EVDEV[' '] = 57;
        ASCII_EVDEV[0x7f] = 111;
    }

    private ImePolicyLogic() {}

    private static void mapKeyRow(int baseEvdev, String normal, String shifted) {
        for (int i = 0; i < normal.length(); i++) {
            ASCII_EVDEV[normal.charAt(i)] = (short) (baseEvdev + i);
            ASCII_EVDEV[shifted.charAt(i)] = (short) ((baseEvdev + i) | 0x100);
        }
    }

    /**
     * Maps US-ASCII characters matching wlbridge's MIN_XKB_KEYMAP to {@code evdev | (shift ? 0x100 : 0)},
     * or 0 when unmapped (e.g. non-ASCII or unsupported control characters).
     */
    public static int asciiToEvdev(char ch) {
        return ch < 128 ? ASCII_EVDEV[ch] : 0;
    }

    public static boolean containsNonAscii(CharSequence s) {
        if (s == null) return false;
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) > 0x7f) return true;
        }
        return false;
    }

    public static String normalizeImeMode(String v) {
        return IME_MODE_OVERLAY.equals(v) ? IME_MODE_OVERLAY : IME_MODE_RESIZE;
    }

    public static String normalizeImeModeOverride(String v) {
        if (IME_MODE_RESIZE.equals(v)) return IME_MODE_RESIZE;
        if (IME_MODE_OVERLAY.equals(v)) return IME_MODE_OVERLAY;
        return "";
    }

    public static String resolveImeMode(String globalMode, String appOverride) {
        String ov = normalizeImeModeOverride(appOverride);
        return !ov.isEmpty() ? ov : normalizeImeMode(globalMode);
    }

    public static boolean isImeOverlay(String mode) {
        return IME_MODE_OVERLAY.equals(mode);
    }

    public static String normalizeHwKbdImeWindowMode(String raw) {
        if (raw == null) return DEFAULT_HW_KBD_IME_WIN;
        String s = raw.trim().toLowerCase(Locale.US);
        if (HW_KBD_IME_WIN_MANUAL.equals(s)) return HW_KBD_IME_WIN_MANUAL;
        if (HW_KBD_IME_WIN_AUTO.equals(s)) return HW_KBD_IME_WIN_AUTO;
        return HW_KBD_IME_WIN_OFF;
    }

    public static String normalizeHwKbdModeOverride(String raw) {
        if (raw == null) return "";
        String s = raw.trim().toLowerCase(Locale.US);
        if (ExternalDisplayLogic.HW_KBD_DIRECT.equals(s)) return ExternalDisplayLogic.HW_KBD_DIRECT;
        if (ExternalDisplayLogic.HW_KBD_ANDROID_IME.equals(s)) return ExternalDisplayLogic.HW_KBD_ANDROID_IME;
        return "";
    }

    public static String resolveHwKbdMode(String globalMode, String displayOverride, String appOverride) {
        String app = normalizeHwKbdModeOverride(appOverride);
        if (!app.isEmpty()) return app;
        String disp = normalizeHwKbdModeOverride(displayOverride);
        if (!disp.isEmpty()) return disp;
        return ExternalDisplayLogic.normalizeHwKbdMode(globalMode);
    }

    public static String normalizeHwKbdImeWindowModeOverride(String raw) {
        if (raw == null) return "";
        String s = raw.trim().toLowerCase(Locale.US);
        if (HW_KBD_IME_WIN_OFF.equals(s) || "passive".equals(s)) return HW_KBD_IME_WIN_OFF;
        if (HW_KBD_IME_WIN_MANUAL.equals(s)) return HW_KBD_IME_WIN_MANUAL;
        if (HW_KBD_IME_WIN_AUTO.equals(s)) return HW_KBD_IME_WIN_AUTO;
        return "";
    }

    public static String resolveHwKbdImeWindowMode(String globalMode, String appOverride) {
        String ov = normalizeHwKbdImeWindowModeOverride(appOverride);
        return !ov.isEmpty() ? ov : normalizeHwKbdImeWindowMode(globalMode);
    }

    public static String normalizeDismissPolicy(String raw) {
        if (raw == null) return DEFAULT_IME_DISMISS_POLICY;
        String s = raw.trim().toLowerCase(Locale.US);
        if (IME_DISMISS_AUTO_RESET.equals(s)) return IME_DISMISS_AUTO_RESET;
        return IME_DISMISS_LATCH;
    }

    public static String normalizeDismissPolicyOverride(String raw) {
        if (raw == null) return "";
        String s = raw.trim().toLowerCase(Locale.US);
        if (IME_DISMISS_LATCH.equals(s)) return IME_DISMISS_LATCH;
        if (IME_DISMISS_AUTO_RESET.equals(s)) return IME_DISMISS_AUTO_RESET;
        return "";
    }

    public static String resolveDismissPolicy(String globalPolicy, String appOverride) {
        String ov = normalizeDismissPolicyOverride(appOverride);
        return !ov.isEmpty() ? ov : normalizeDismissPolicy(globalPolicy);
    }

    public static String normalizeAutoPopupOverride(String raw) {
        if (raw == null) return "";
        String s = raw.trim().toLowerCase(Locale.US);
        if (AUTO_POPUP_ON.equals(s)) return AUTO_POPUP_ON;
        if (AUTO_POPUP_OFF.equals(s)) return AUTO_POPUP_OFF;
        return "";
    }

    public static boolean resolveAutoPopup(boolean globalAutoPopup, String appOverride,
                                           boolean legacyDisableAutoIme) {
        String ov = normalizeAutoPopupOverride(appOverride);
        if (AUTO_POPUP_ON.equals(ov)) return true;
        if (AUTO_POPUP_OFF.equals(ov)) return false;
        if (legacyDisableAutoIme) return false;
        return globalAutoPopup;
    }

    public static boolean isAndroidImeHwKbdMode(String hwKbdMode) {
        return ExternalDisplayLogic.HW_KBD_ANDROID_IME.equals(
            ExternalDisplayLogic.normalizeHwKbdMode(hwKbdMode));
    }

    /**
     * Classifies the focused Linux window into its orthogonal IME protocol state.
     */
    public static GuestTarget classifyGuestTarget(boolean hasWindow,
                                                  boolean wlImeEnabled,
                                                  boolean wlSuppressAuto,
                                                  boolean clientHasTextInput,
                                                  boolean isX11Window,
                                                  boolean hasX11Socket,
                                                  boolean hasExtXimFocus) {
        if (!hasWindow) return GuestTarget.NONE;
        if (wlImeEnabled) {
            return wlSuppressAuto ? GuestTarget.WL_TEXT_SUPPRESSED : GuestTarget.WL_TEXT_ACTIVE;
        }
        if (hasExtXimFocus && isX11Window) {
            return GuestTarget.X11_EXT_XIM;
        }
        if (clientHasTextInput) {
            return GuestTarget.WL_TEXT_IDLE;
        }
        if (isX11Window && hasX11Socket) {
            return GuestTarget.X11_XTEST;
        }
        return GuestTarget.WL_NO_PROTOCOL;
    }

    /**
     * Pure deterministic evaluator mapping (GuestTarget, HostContext, EffectiveImeConfig,
     * UserOverride, imeWindowVisible) to orthogonal Android L1/L2 and floating-button outputs.
     */
    public static ImeDecision evaluate(GuestTarget target,
                                       boolean hwKeyboardActive,
                                       EffectiveImeConfig cfg,
                                       UserOverride override,
                                       boolean imeWindowVisible) {
        EffectiveImeConfig c = cfg != null ? cfg
            : new EffectiveImeConfig(IME_MODE_RESIZE, true,
                ExternalDisplayLogic.HW_KBD_ANDROID_IME, DEFAULT_HW_KBD_IME_WIN, DEFAULT_IME_DISMISS_POLICY);
        boolean overlay = c.isLayoutOverlay();
        GuestTarget t = target != null ? target : GuestTarget.NONE;
        UserOverride ov = override != null ? override : UserOverride.AUTO;

        if (t == GuestTarget.NONE) {
            return new ImeDecision(BindingState.UNBOUND, SoftUiIntent.HIDE, FloatingBtnState.HIDDEN, overlay);
        }

        if (ov == UserOverride.FORCE_OFF) {
            FloatingBtnState btn = FloatingBtnState.HIDDEN;
            if (!hwKeyboardActive) {
                btn = FloatingBtnState.INACTIVE;
            } else if (c.isAndroidImeHwKbd()
                    && (HW_KBD_IME_WIN_MANUAL.equals(c.hwKbdSoftUi)
                        || HW_KBD_IME_WIN_AUTO.equals(c.hwKbdSoftUi))) {
                btn = FloatingBtnState.INACTIVE;
            }
            return new ImeDecision(BindingState.UNBOUND, SoftUiIntent.HIDE, btn, overlay);
        }

        if (ov == UserOverride.FORCE_ON) {
            BindingState bind;
            switch (t) {
                case WL_TEXT_ACTIVE:
                case WL_TEXT_SUPPRESSED:
                    bind = BindingState.BOUND_WAYLAND;
                    break;
                case X11_EXT_XIM:
                    bind = BindingState.BOUND_X11_XIM;
                    break;
                case X11_XTEST:
                    bind = BindingState.BOUND_X11_XTEST;
                    break;
                case WL_TEXT_IDLE:
                case WL_NO_PROTOCOL:
                default:
                    bind = BindingState.BOUND_RAW_ASCII;
                    break;
            }
            FloatingBtnState btn;
            if (!hwKeyboardActive) {
                btn = (!c.autoPopup || t != GuestTarget.WL_TEXT_ACTIVE)
                    ? FloatingBtnState.ACTIVE : FloatingBtnState.HIDDEN;
            } else if (c.isAndroidImeHwKbd()
                    && (HW_KBD_IME_WIN_MANUAL.equals(c.hwKbdSoftUi)
                        || HW_KBD_IME_WIN_AUTO.equals(c.hwKbdSoftUi))) {
                btn = FloatingBtnState.ACTIVE;
            } else {
                btn = FloatingBtnState.HIDDEN;
            }
            return new ImeDecision(bind, SoftUiIntent.SHOW, btn, overlay);
        }

        /* UserOverride.AUTO */
        if (!hwKeyboardActive) {
            switch (t) {
                case WL_TEXT_ACTIVE:
                case X11_EXT_XIM: {
                    BindingState bind = (t == GuestTarget.X11_EXT_XIM)
                        ? BindingState.BOUND_X11_XIM : BindingState.BOUND_WAYLAND;
                    SoftUiIntent ui = c.autoPopup ? SoftUiIntent.SHOW : SoftUiIntent.PASSIVE;
                    FloatingBtnState btn = c.autoPopup
                        ? FloatingBtnState.HIDDEN
                        : (imeWindowVisible ? FloatingBtnState.ACTIVE : FloatingBtnState.INACTIVE);
                    return new ImeDecision(bind, ui, btn, overlay);
                }
                case WL_TEXT_SUPPRESSED: {
                    FloatingBtnState btn = c.autoPopup ? FloatingBtnState.HIDDEN : FloatingBtnState.INACTIVE;
                    return new ImeDecision(BindingState.BOUND_WAYLAND, SoftUiIntent.PASSIVE, btn, overlay);
                }
                case WL_TEXT_IDLE: {
                    FloatingBtnState btn = c.autoPopup ? FloatingBtnState.HIDDEN : FloatingBtnState.INACTIVE;
                    return new ImeDecision(BindingState.UNBOUND, SoftUiIntent.HIDE, btn, overlay);
                }
                case WL_NO_PROTOCOL:
                case X11_XTEST:
                default:
                    return new ImeDecision(BindingState.UNBOUND, SoftUiIntent.HIDE, FloatingBtnState.INACTIVE, overlay);
            }
        }

        /* Hardware keyboard active + AUTO */
        if (!c.isAndroidImeHwKbd()) {
            /* Direct Linux raw-key mode */
            return new ImeDecision(BindingState.UNBOUND, SoftUiIntent.HIDE, FloatingBtnState.HIDDEN, overlay);
        }

        /* Hardware keyboard active + android_ime + AUTO */
        boolean isManualUi = HW_KBD_IME_WIN_MANUAL.equals(c.hwKbdSoftUi);
        boolean isAutoUi = HW_KBD_IME_WIN_AUTO.equals(c.hwKbdSoftUi);
        switch (t) {
            case WL_TEXT_ACTIVE:
            case X11_EXT_XIM: {
                BindingState bind = (t == GuestTarget.X11_EXT_XIM)
                    ? BindingState.BOUND_X11_XIM : BindingState.BOUND_WAYLAND;
                SoftUiIntent ui = (isAutoUi && c.autoPopup) ? SoftUiIntent.SHOW : SoftUiIntent.PASSIVE;
                FloatingBtnState btn;
                if (isManualUi) {
                    btn = imeWindowVisible ? FloatingBtnState.ACTIVE : FloatingBtnState.INACTIVE;
                } else if (isAutoUi && !c.autoPopup) {
                    btn = imeWindowVisible ? FloatingBtnState.ACTIVE : FloatingBtnState.INACTIVE;
                } else {
                    btn = FloatingBtnState.HIDDEN;
                }
                return new ImeDecision(bind, ui, btn, overlay);
            }
            case WL_TEXT_SUPPRESSED: {
                FloatingBtnState btn = isManualUi ? FloatingBtnState.INACTIVE : FloatingBtnState.HIDDEN;
                return new ImeDecision(BindingState.BOUND_WAYLAND, SoftUiIntent.PASSIVE, btn, overlay);
            }
            case X11_XTEST: {
                FloatingBtnState btn = (isManualUi || isAutoUi)
                    ? (imeWindowVisible ? FloatingBtnState.ACTIVE : FloatingBtnState.INACTIVE)
                    : FloatingBtnState.HIDDEN;
                return new ImeDecision(BindingState.BOUND_X11_XTEST, SoftUiIntent.PASSIVE, btn, overlay);
            }
            case WL_TEXT_IDLE: {
                FloatingBtnState btn = isManualUi
                    ? FloatingBtnState.INACTIVE
                    : ((isAutoUi && !c.autoPopup) ? FloatingBtnState.INACTIVE : FloatingBtnState.HIDDEN);
                return new ImeDecision(BindingState.UNBOUND, SoftUiIntent.HIDE, btn, overlay);
            }
            case WL_NO_PROTOCOL:
            default: {
                FloatingBtnState btn = (isManualUi || isAutoUi)
                    ? FloatingBtnState.INACTIVE : FloatingBtnState.HIDDEN;
                return new ImeDecision(BindingState.UNBOUND, SoftUiIntent.HIDE, btn, overlay);
            }
        }
    }

    /**
     * Computes the next UserOverride when the user invokes toggle (Ctrl+Alt+K or floating button).
     *
     * When triggered from the physical keyboard shortcut while Android IME is bound in PASSIVE
     * mode, toggles straight to FORCE_OFF (true UNBOUND -> direct Linux). When triggered from the
     * on-screen floating button while soft keyboard is hidden, summons soft keyboard (FORCE_ON).
     */
    public static UserOverride nextOverrideOnToggle(UserOverride current,
                                                    GuestTarget target,
                                                    boolean hwKeyboardActive,
                                                    EffectiveImeConfig cfg,
                                                    boolean imeWindowVisible,
                                                    boolean fromFloatingButton) {
        GuestTarget t = target != null ? target : GuestTarget.NONE;
        if (t == GuestTarget.NONE) return UserOverride.AUTO;
        UserOverride cur = current != null ? current : UserOverride.AUTO;

        if (cur == UserOverride.FORCE_OFF) {
            ImeDecision autoDec = evaluate(t, hwKeyboardActive, cfg, UserOverride.AUTO, false);
            if (fromFloatingButton) {
                return autoDec.softUi == SoftUiIntent.SHOW ? UserOverride.AUTO : UserOverride.FORCE_ON;
            }
            return autoDec.binding.isBound() ? UserOverride.AUTO : UserOverride.FORCE_ON;
        }

        if (cur == UserOverride.FORCE_ON) {
            ImeDecision autoDec = evaluate(t, hwKeyboardActive, cfg, UserOverride.AUTO, false);
            if (hwKeyboardActive) {
                return autoDec.binding.isBound() ? UserOverride.FORCE_OFF : UserOverride.AUTO;
            }
            return autoDec.softUi == SoftUiIntent.SHOW ? UserOverride.FORCE_OFF : UserOverride.AUTO;
        }

        /* cur == AUTO */
        ImeDecision curDec = evaluate(t, hwKeyboardActive, cfg, UserOverride.AUTO, imeWindowVisible);
        if (imeWindowVisible) {
            return UserOverride.FORCE_OFF;
        }
        if (fromFloatingButton) {
            return UserOverride.FORCE_ON;
        }
        if (curDec.binding.isBound()) {
            return UserOverride.FORCE_OFF;
        }
        return UserOverride.FORCE_ON;
    }

    public static UserOverride nextOverrideOnWindowChanged(UserOverride current, String dismissPolicy) {
        if (current == UserOverride.FORCE_ON) return UserOverride.AUTO;
        if (current == UserOverride.FORCE_OFF) {
            return IME_DISMISS_LATCH.equals(normalizeDismissPolicy(dismissPolicy))
                ? UserOverride.FORCE_OFF : UserOverride.AUTO;
        }
        return UserOverride.AUTO;
    }

    public static UserOverride nextOverrideOnTextInputEnable(UserOverride current,
                                                             String dismissPolicy,
                                                             boolean isFreshEnable) {
        if (current == UserOverride.FORCE_OFF && isFreshEnable
                && IME_DISMISS_AUTO_RESET.equals(normalizeDismissPolicy(dismissPolicy))) {
            return UserOverride.AUTO;
        }
        return current != null ? current : UserOverride.AUTO;
    }

    public static UserOverride nextOverrideOnHwKeyboardChanged(UserOverride current,
                                                               boolean wasHwKbd,
                                                               boolean nowHwKbd) {
        UserOverride cur = current != null ? current : UserOverride.AUTO;
        if (wasHwKbd && !nowHwKbd) {
            /* Never trap a touch-only user in FORCE_OFF after detaching a physical keyboard. */
            return UserOverride.AUTO;
        }
        if (!wasHwKbd && nowHwKbd && cur == UserOverride.FORCE_ON) {
            return UserOverride.AUTO;
        }
        return cur;
    }

    public static UserOverride nextOverrideOnImeInsetsHidden(UserOverride current,
                                                             boolean hwKeyboardActive,
                                                             boolean wasSoftVisible) {
        UserOverride cur = current != null ? current : UserOverride.AUTO;
        if (cur == UserOverride.FORCE_ON && (!hwKeyboardActive || wasSoftVisible)) {
            return UserOverride.AUTO;
        }
        return cur;
    }

    /**
     * Computes the exact view-coordinate tap-near-IME-cursor bounding box used by
     * {@link #isTapNearImeCursor}, allowing the visual IME debug overlay to render the real hit zone.
     */
    public static RectBox computeTapNearCursorBox(float curX, float curY, float curW, float curH, float density) {
        float d = (Float.isFinite(density) && density > 0f) ? density : 1f;
        float padY = 24f * d;
        float padLeft = 100f * d;
        float padRight = (curW <= Math.round(4f * d)) ? 960f * d : 120f * d;
        return new RectBox(curX - padLeft, curY - padY, curX + Math.max(0f, curW) + padRight, curY + Math.max(0f, curH) + padY);
    }

    /**
     * Maps a zwp_text_input_v3 cursor rectangle into host View coordinates for visual debug rendering.
     */
    public static RectBox computeMappedCursorBox(int curX, int curY, int curW, int curH,
                                                 float offsetX, float offsetY,
                                                 float scaleX, float scaleY, float density) {
        if (curW <= 0 && curH <= 0) return null;
        if (!Float.isFinite(offsetX) || !Float.isFinite(offsetY)
                || !Float.isFinite(scaleX) || !Float.isFinite(scaleY)
                || scaleX <= 0f || scaleY <= 0f) {
            return null;
        }
        float d = (Float.isFinite(density) && density > 0f) ? density : 1f;
        float left = offsetX + curX * scaleX;
        float top = offsetY + curY * scaleY;
        float w = curW > 0 ? curW * scaleX : Math.max(2f, 2f * d);
        float h = curH > 0 ? curH * scaleY : Math.max(1f, 18f * d);
        if (!Float.isFinite(left) || !Float.isFinite(top) || !Float.isFinite(w) || !Float.isFinite(h)) {
            return null;
        }
        return new RectBox(left, top, left + Math.max(2f, w), top + Math.max(2f, h));
    }

    /**
     * Returns true when a tap is near the client's zwp_text_input_v3 cursor rectangle.
     * Clients like SDL3/osu! report a zero-width left-edge caret for wide LTR search boxes,
     * so narrow carets extend further to the right while keeping a tight vertical band.
     */
    static boolean isTapNearImeCursor(float tapX, float tapY, int curX, int curY, int curW, int curH, float density) {
        float d = density > 0f ? density : 1f;
        float padY = 24f * d;
        float padLeft = 100f * d;
        float padRight = (curW <= Math.round(4f * d)) ? 960f * d : 120f * d;
        return tapY >= curY - padY && tapY <= curY + curH + padY
            && tapX >= curX - padLeft && tapX <= curX + curW + padRight;
    }

    /** Android InputConnection.CURSOR_UPDATE_IMMEDIATE (1 << 0). */
    public static final int CURSOR_UPDATE_IMMEDIATE = 1;
    /** Android InputConnection.CURSOR_UPDATE_MONITOR (1 << 1). */
    public static final int CURSOR_UPDATE_MONITOR = 1 << 1;

    /** Pure-JVM view-local insertion marker geometry for Android CursorAnchorInfo. */
    public static final class CursorAnchorRect {
        public final float x;
        public final float top;
        public final float baseline;
        public final float bottom;
        public final boolean visible;

        CursorAnchorRect(float x, float top, float baseline, float bottom, boolean visible) {
            this.x = x;
            this.top = top;
            this.baseline = baseline;
            this.bottom = bottom;
            this.visible = visible;
        }
    }

    public static boolean shouldEmitImmediateCursorUpdate(int cursorUpdateMode) {
        return (cursorUpdateMode & CURSOR_UPDATE_IMMEDIATE) != 0;
    }

    public static boolean shouldMonitorCursorUpdates(int cursorUpdateMode) {
        return (cursorUpdateMode & CURSOR_UPDATE_MONITOR) != 0;
    }

    /**
     * Maps a zwp_text_input_v3 cursor rectangle (in window-local physical pixels) into the
     * host View's pixel coordinates for Android {@code CursorAnchorInfo.Builder.setInsertionMarkerLocation}.
     * Returns {@code null} when inputs are invalid or non-finite.
     */
    public static CursorAnchorRect computeCursorAnchorRect(
            int curX, int curY, int curW, int curH,
            float offsetX, float offsetY, float scaleX, float scaleY,
            int viewW, int viewH, float density) {
        if ((curW <= 0 && curH <= 0) || viewW <= 0 || viewH <= 0) return null;
        if (!Float.isFinite(offsetX) || !Float.isFinite(offsetY)
                || !Float.isFinite(scaleX) || !Float.isFinite(scaleY)
                || scaleX <= 0f || scaleY <= 0f) {
            return null;
        }
        float d = (Float.isFinite(density) && density > 0f) ? density : 1f;
        float left = offsetX + curX * scaleX;
        float top = offsetY + curY * scaleY;
        float w = Math.max(0f, curW) * scaleX;
        float h = curH > 0 ? curH * scaleY : Math.max(1f, 18f * d);
        if (!Float.isFinite(left) || !Float.isFinite(top) || !Float.isFinite(w) || !Float.isFinite(h)) {
            return null;
        }
        float bottom = top + Math.max(1f, h);
        boolean visible = bottom > 0f && top < viewH && (left + Math.max(1f, w)) > 0f && left < viewW;

        float x = left;
        float outTop = top;
        float outBottom = bottom;
        if (visible) {
            x = Math.max(0f, Math.min((float) viewW, x));
            outTop = Math.max(0f, Math.min((float) viewH, outTop));
            outBottom = Math.max(outTop, Math.min((float) viewH, outBottom));
        }
        float outH = outBottom - outTop;
        float baseline = outH >= 2f ? (outBottom - Math.max(1f, outH * 0.15f)) : outBottom;
        if (baseline < outTop) baseline = outTop;
        return new CursorAnchorRect(x, outTop, baseline, outBottom, visible);
    }

    /**
     * Returns true when a zwp_text_input_v3 enable commit matches Qt QAbstractItemView
     * (QListView/QTreeView/QTableView) type-ahead search rather than a text editor: no
     * surrounding text, default/unchanged content type (hint=0 or 7, purpose=0 — Qt omits
     * set_content_type when re-enabling with unchanged ImhNone), and a wide/square item
     * cell rect (logical w >= 24 && w >= h) instead of a narrow text caret.
     */
    public static boolean isNonTextItemViewIme(boolean hasSurrounding, int hint, int purpose, int curLogW, int curLogH) {
        return !hasSurrounding && (hint == 0 || hint == 7) && purpose == 0
            && curLogW >= 24 && curLogH > 0 && curLogW >= curLogH;
    }

    /**
     * Binds an Android InputConnection for X11/Xwayland windows when a hardware keyboard is active
     * (so host IMEs can compose CJK and commit through X11ImeBridge without popping up a soft keyboard).
     */
    static boolean shouldBindHwX11Ime(boolean hasWindow, boolean hwKeyboard, boolean imeEnabled,
                                      boolean clientHasTextInput, boolean isX11Window,
                                      boolean hasX11Socket) {
        return hasWindow && hwKeyboard && !imeEnabled && !clientHasTextInput
            && isX11Window && hasX11Socket;
    }

    /**
     * Determines whether an active physical alphabetic keyboard is attached.
     * Combines Android Configuration state with an InputManager probe so OEM overrides
     * (e.g. ColorOS hardKeyboardHidden=YES) and USB-C/Bluetooth Configuration lag still
     * register as active while folded tablet pogo keyboards without an external alphabetic
     * device return false.
     */
    static boolean isHardwareKeyboardActive(boolean configHasHwKbd, boolean configHwKbdVisible,
                                            boolean hasEnabledExternalAlphaKeyboard) {
        return (configHasHwKbd && configHwKbdVisible) || hasEnabledExternalAlphaKeyboard;
    }

    /**
     * Suppresses Android InputConnection binding when a physical keyboard is active in
     * {@code direct} mode (unless manually overridden via kbdBtn or shortcut). Applies to both
     * external display projection hosts and single-screen/desktop/XR hosts configured for direct mode.
     */
    static boolean shouldSuppressAndroidImeBinding(boolean hwKeyboardActive,
                                                   String hwKbdMode, boolean manualImeOverride) {
        return hwKeyboardActive && !manualImeOverride && !isAndroidImeHwKbdMode(hwKbdMode);
    }

    /**
     * Returns true when automatic / tap-to-reshow IME window requests are permitted under the
     * current hardware-keyboard mode. Always true without a physical keyboard; with a physical
     * keyboard, permitted only in {@code android_ime} mode with {@link #HW_KBD_IME_WIN_AUTO}.
     */
    public static boolean shouldAllowAutoImeWindow(boolean hwKeyboardActive,
                                                   boolean suppressEditorBinding,
                                                   String hwKbdMode,
                                                   String hwKbdImeWindowMode) {
        if (suppressEditorBinding) return false;
        if (!hwKeyboardActive) return true;
        return isAndroidImeHwKbdMode(hwKbdMode)
            && HW_KBD_IME_WIN_AUTO.equals(normalizeHwKbdImeWindowMode(hwKbdImeWindowMode));
    }

    /**
     * Returns true only when soft IME should be auto-shown for a Wayland text-input field.
     * Preserves legacy behavior where an active physical keyboard blocks auto-show unless
     * {@link #HW_KBD_IME_WIN_AUTO} is explicitly enabled in {@code android_ime} mode.
     */
    static boolean shouldAutoShowSoftIme(boolean autoImeDisabled, boolean suppressAuto,
                                         boolean hwKeyboardActive, boolean suppressEditorBinding) {
        return shouldAutoShowSoftIme(autoImeDisabled, suppressAuto, hwKeyboardActive,
            suppressEditorBinding, ExternalDisplayLogic.HW_KBD_DIRECT, HW_KBD_IME_WIN_OFF);
    }

    public static boolean shouldAutoShowSoftIme(boolean autoImeDisabled, boolean suppressAuto,
                                                boolean hwKeyboardActive, boolean suppressEditorBinding,
                                                String hwKbdMode, String hwKbdImeWindowMode) {
        return !autoImeDisabled && !suppressAuto
            && shouldAllowAutoImeWindow(hwKeyboardActive, suppressEditorBinding,
                hwKbdMode, hwKbdImeWindowMode);
    }

    /**
     * Decides whether the single-screen draggable floating IME toggle button should be shown.
     * Touch-only keeps the legacy visibility rule. With a physical keyboard attached:
     * {@code direct} mode and {@link #HW_KBD_IME_WIN_OFF} always hide it;
     * {@link #HW_KBD_IME_WIN_MANUAL} shows it for any active window (including active
     * {@code zwp_text_input_v3} editors) so candidate bars can be summoned on demand;
     * {@link #HW_KBD_IME_WIN_AUTO} shows it only for non-auto-popup or X11/non-text-input windows.
     */
    public static boolean shouldShowFloatingImeButton(boolean hasWindow,
                                                      boolean hwKeyboardActive,
                                                      boolean suppressEditorBinding,
                                                      String hwKbdMode,
                                                      String hwKbdImeWindowMode,
                                                      boolean autoImeDisabled,
                                                      boolean imeEnabled,
                                                      boolean imeManual,
                                                      boolean hasTextInput,
                                                      boolean imeHwX11) {
        if (!hasWindow) return false;
        if (!hwKeyboardActive) {
            return autoImeDisabled || (!imeEnabled && (imeManual || !hasTextInput));
        }
        if (suppressEditorBinding || !isAndroidImeHwKbdMode(hwKbdMode)) {
            return false;
        }
        String mode = normalizeHwKbdImeWindowMode(hwKbdImeWindowMode);
        if (HW_KBD_IME_WIN_MANUAL.equals(mode)) {
            return true;
        }
        if (HW_KBD_IME_WIN_AUTO.equals(mode)) {
            return autoImeDisabled || (!imeEnabled && (imeManual || imeHwX11 || !hasTextInput));
        }
        return false;
    }

    /**
     * Keeps {@code imeManualOverride} active when {@code showSoftInput()} produces no visible IME
     * window only in hardware-keyboard {@code direct} mode (where the override is needed to keep
     * the Android {@code InputConnection} bound). In {@code android_ime} mode binding is already
     * unsuppressed, so clearing the override avoids leaving the toggle button stuck active.
     */
    public static boolean shouldKeepManualOverrideWhenImeHidden(boolean hwKeyboardActive,
                                                                String hwKbdMode) {
        return hwKeyboardActive && !isAndroidImeHwKbdMode(hwKbdMode);
    }

    /**
     * Decides whether a key event should be intercepted in View.onKeyPreIme() before Android IME
     * receives it. Protects Ctrl/Alt/Meta shortcuts, Shift+Space, and forced pre-IME keys (plus
     * paired repeat/UP of already-intercepted DOWN keys) from IME theft while preserving virtual
     * keyboards, system keys, gamepads, bare Shift EN/CN toggles, and active CJK composition.
     */
    public static boolean shouldInterceptKeyPreIme(boolean isVirtualKeyboard,
                                                   boolean isSystemKey,
                                                   boolean isGamepadSource,
                                                   boolean imeComposing,
                                                   boolean hasCtrlAltMeta,
                                                   boolean isShiftSpace,
                                                   boolean forcePreImeKey,
                                                   boolean trackedPreImeDown) {
        if (isVirtualKeyboard || isSystemKey || isGamepadSource) return false;
        if (trackedPreImeDown) return true;
        if (imeComposing) return false;
        return hasCtrlAltMeta || isShiftSpace || forcePreImeKey;
    }

    private static int resolveVirtualModChar(char ch, int mods) {
        int code = asciiToEvdev(ch);
        if (code == 0) return 0;
        int evdev = code & 0xFF;
        boolean needShift = (code & SHIFT_FLAG) != 0;
        boolean hasNonShift = (mods & NON_SHIFT_VIRT_MODS) != 0;
        boolean hasShift = (mods & ModifierRailLogic.MOD_SHIFT) != 0;
        if (hasNonShift) {
            if (!hasShift && ch >= 'A' && ch <= 'Z') {
                needShift = false;
            }
            if (hasShift) {
                needShift = true;
            }
        } else {
            needShift = true;
        }
        return evdev | (needShift ? SHIFT_FLAG : 0);
    }

    /**
     * Resolves a single ASCII character to a synthetic evdev shortcut {@code evdev | (shift ? 0x100 : 0)}
     * when a virtual modifier is active and no prior IME composition is in progress, or 0 otherwise.
     * Strips soft-keyboard auto-capitalization Shift for {@code 'A'..'Z'} when a non-Shift virtual
     * modifier is active without virtual Shift, while preserving shifted ASCII punctuation.
     */
    public static int resolveVirtualModTextShortcut(CharSequence text, int virtualModMask,
                                                    boolean hadPriorComposing) {
        int mods = virtualModMask & ModifierRailLogic.MOD_MASK;
        if (mods == 0 || hadPriorComposing || text == null || text.length() != 1) return 0;
        return resolveVirtualModChar(text.charAt(0), mods);
    }

    /**
     * Resolves single-step soft-IME delete operations ({@code before=1, after=0} -> Backspace;
     * {@code before=0, after=1} -> Forward Delete) to an evdev code when a non-Shift virtual
     * modifier (Ctrl/Alt/Super) is active and no prior IME composition is in progress, or 0 otherwise.
     */
    public static int resolveVirtualModDeleteShortcut(int beforeLength, int afterLength,
                                                      int virtualModMask, boolean hadPriorComposing) {
        int mods = virtualModMask & ModifierRailLogic.MOD_MASK;
        if ((mods & NON_SHIFT_VIRT_MODS) == 0 || hadPriorComposing) return 0;
        if (beforeLength == 1 && afterLength == 0) return EVDEV_BACKSPACE;
        if (beforeLength == 0 && afterLength == 1) return EVDEV_DELETE;
        return 0;
    }

    /**
     * UTF-16 char-count variant of {@link #resolveVirtualModDeleteShortcut} for
     * {@code InputConnection.deleteSurroundingText()}: treats a single UTF-16 surrogate pair
     * ({@code beforeChars=2, afterChars=0} or {@code beforeChars=0, afterChars=2}) as one
     * code point so {@code Ctrl+Backspace}/{@code Ctrl+Delete} still triggers next to emoji.
     */
    public static int resolveVirtualModDeleteChars(int beforeChars, int afterChars,
                                                   CharSequence textBeforeCursor,
                                                   CharSequence textAfterCursor,
                                                   int virtualModMask,
                                                   boolean hadPriorComposing) {
        int effBefore = beforeChars;
        int effAfter = afterChars;
        if (beforeChars == 2 && afterChars == 0 && textBeforeCursor != null
                && textBeforeCursor.length() >= 2) {
            int n = textBeforeCursor.length();
            if (Character.isHighSurrogate(textBeforeCursor.charAt(n - 2))
                    && Character.isLowSurrogate(textBeforeCursor.charAt(n - 1))) {
                effBefore = 1;
            }
        } else if (beforeChars == 0 && afterChars == 2 && textAfterCursor != null
                && textAfterCursor.length() >= 2) {
            if (Character.isHighSurrogate(textAfterCursor.charAt(0))
                    && Character.isLowSurrogate(textAfterCursor.charAt(1))) {
                effAfter = 1;
            }
        }
        return resolveVirtualModDeleteShortcut(effBefore, effAfter, virtualModMask, hadPriorComposing);
    }

    private static boolean isAsciiAlnum(int cp) {
        return (cp >= 'a' && cp <= 'z') || (cp >= 'A' && cp <= 'Z') || (cp >= '0' && cp <= '9');
    }

    /**
     * Returns true when a {@code commitText} delta appended to {@code suppressedComposing}
     * represents a single code point (including emoji surrogate pairs) or short trailing
     * non-ASCII-alphanumeric text (e.g. Gboard auto-spaced {@code ", "}, CRLF, compound emoji,
     * or CJK), rather than a multi-letter ASCII word paste (e.g. {@code "clipboard"}).
     */
    private static boolean isSuppressedCommitDelta(String delta) {
        if (delta == null || delta.isEmpty()) return false;
        int cpCount = Character.codePointCount(delta, 0, delta.length());
        if (cpCount == 1) return true;
        if (cpCount > 8) return false;
        for (int i = 0; i < delta.length(); ) {
            int cp = delta.codePointAt(i);
            if (isAsciiAlnum(cp)) return false;
            i += Character.charCount(cp);
        }
        return true;
    }

    /**
     * Evaluates {@code InputConnection.setComposingText()} against active virtual modifiers and any
     * already-intercepted composing text awaiting a deferred {@code restartInput()}.
     * Only non-Shift virtual modifiers (Ctrl/Alt/Super) intercept composing text so virtual Shift
     * never hijacks Pinyin or Gboard symbol layouts.
     */
    public static SoftImeAction evaluateComposingShortcut(CharSequence text,
                                                          String suppressedComposing,
                                                          boolean hadPriorComposing,
                                                          int virtualModMask) {
        if (hadPriorComposing) return SoftImeAction.PASS;
        String s = text != null ? text.toString() : "";
        String sup = suppressedComposing != null ? suppressedComposing : "";
        int mods = virtualModMask & ModifierRailLogic.MOD_MASK;
        boolean hasNonShift = (mods & NON_SHIFT_VIRT_MODS) != 0;

        if (!sup.isEmpty()) {
            if (s.equals(sup)) {
                return SoftImeAction.swallow(sup, true);
            }
            if (s.isEmpty()) {
                return SoftImeAction.SWALLOW_CLEAR;
            }
            if (s.length() < sup.length() && sup.startsWith(s)) {
                return SoftImeAction.swallow(s, true);
            }
            if (s.startsWith(sup) && s.length() > sup.length()) {
                String delta = s.substring(sup.length());
                if (hasNonShift && delta.length() == 1) {
                    int code = resolveVirtualModChar(delta.charAt(0), mods);
                    if (code != 0) {
                        return SoftImeAction.sendKey(code & 0xFF, (code & SHIFT_FLAG) != 0, s, true);
                    }
                }
                return SoftImeAction.commitDelta(delta, s, true);
            }
            /* Fall through to single-char shortcut check in case the IME reset its own composing span. */
        }

        if (!hasNonShift || s.length() != 1) return SoftImeAction.PASS;
        int code = resolveVirtualModChar(s.charAt(0), mods);
        if (code == 0) return SoftImeAction.PASS;
        return SoftImeAction.sendKey(code & 0xFF, (code & SHIFT_FLAG) != 0, s, true);
    }

    /**
     * Evaluates {@code InputConnection.commitText()} against active virtual modifiers and any
     * already-intercepted composing text awaiting a deferred {@code restartInput()}.
     */
    public static SoftImeAction evaluateCommitShortcut(CharSequence text,
                                                       String suppressedComposing,
                                                       boolean hadPriorComposing,
                                                       int virtualModMask) {
        if (hadPriorComposing) return SoftImeAction.PASS;
        String s = text != null ? text.toString() : "";
        String sup = suppressedComposing != null ? suppressedComposing : "";
        int mods = virtualModMask & ModifierRailLogic.MOD_MASK;

        if (!sup.isEmpty()) {
            if (s.equals(sup)) {
                return SoftImeAction.SWALLOW_CLEAR;
            }
            if (s.startsWith(sup) && s.length() > sup.length()) {
                String delta = s.substring(sup.length());
                if (delta.length() == 1 && mods != 0) {
                    int code = resolveVirtualModChar(delta.charAt(0), mods);
                    if (code != 0) {
                        return SoftImeAction.sendKey(code & 0xFF, (code & SHIFT_FLAG) != 0, "", false);
                    }
                }
                if (isSuppressedCommitDelta(delta)) {
                    return SoftImeAction.passThroughWithText(delta);
                }
            }
            /* Fall through to single-char shortcut check in case the IME reset its own composing span. */
        }

        if (mods == 0 || s.length() != 1) return SoftImeAction.PASS;
        int code = resolveVirtualModChar(s.charAt(0), mods);
        if (code == 0) return SoftImeAction.PASS;
        return SoftImeAction.sendKey(code & 0xFF, (code & SHIFT_FLAG) != 0, "", false);
    }
}
