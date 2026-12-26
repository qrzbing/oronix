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
    /** Overlay (the guest window is never resized) plus a view pan that keeps the caret above the keyboard. */
    public static final String IME_MODE_PAN = "pan";

    public static final String HW_KBD_IME_WIN_OFF = "off";
    public static final String HW_KBD_IME_WIN_MANUAL = "manual";
    public static final String HW_KBD_IME_WIN_AUTO = "auto";
    public static final String DEFAULT_HW_KBD_IME_WIN = HW_KBD_IME_WIN_OFF;

    public static final String FLOATING_BTN_AUTO = "auto";
    public static final String FLOATING_BTN_ALWAYS = "always";
    public static final String FLOATING_BTN_NEVER = "never";
    public static final String DEFAULT_FLOATING_BTN_MODE = FLOATING_BTN_AUTO;

    public static final String ACTION_TOGGLE_SOFT_UI = "toggle_soft_ui";
    public static final String ACTION_TOGGLE_BRIDGE = "toggle_bridge";
    public static final String ACTION_IME_PICKER = "ime_picker";
    public static final String ACTION_MENU = "action_menu";
    public static final String ACTION_RESET_AUTO = "reset_auto";
    public static final String ACTION_NONE = "none";
    public static final String DEFAULT_FLOATING_BTN_TAP_ACTION = ACTION_TOGGLE_SOFT_UI;
    public static final String DEFAULT_FLOATING_BTN_LONG_PRESS_ACTION = ACTION_MENU;

    public static final String IME_DISMISS_LATCH = "latch";
    public static final String IME_DISMISS_AUTO_RESET = "auto_reset";
    public static final String DEFAULT_IME_DISMISS_POLICY = IME_DISMISS_LATCH;

    public static final String AUTO_POPUP_ON = "on";
    public static final String AUTO_POPUP_OFF = "off";

    /**
     * Soft-keyboard auto-show threshold: the weakest evidence of "the user wants to type" that
     * suffices to show the soft keyboard on a touch screen. Totally ordered:
     * focus (editor merely focused) &lt; tap (user tapped inside the editor) &lt; manual (explicit
     * host trigger only: floating button, shortcut, action menu).
     */
    public static final String AUTO_SHOW_FOCUS = "focus";
    public static final String AUTO_SHOW_TAP = "tap";
    public static final String AUTO_SHOW_MANUAL = "manual";
    public static final String DEFAULT_AUTO_SHOW = AUTO_SHOW_FOCUS;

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

    /**
     * The 3 physically realizable Android IME levels forming a total order (0 < 1 < 2):
     * 0 (DIRECT): L1=UNBOUND, L2=HIDE — pure Linux passthrough; physical keys never wake IME.
     * 1 (BRIDGE): L1=BOUND_*, L2=PASSIVE — InputConnection bound without forcing soft keyboard.
     * 2 (SHOW):   L1=BOUND_*, L2=SHOW — InputConnection bound + active soft keyboard / IME panel.
     */
    public enum ImeLevel {
        DIRECT,
        BRIDGE,
        SHOW;

        public int rank() {
            if (this == SHOW) return 2;
            if (this == BRIDGE) return 1;
            return 0;
        }
    }

    /** Floating IME button presentation state reflecting the 3-level lattice. */
    public enum FloatingBtnState {
        HIDDEN,
        DIRECT,
        BRIDGE,
        SHOW
    }

    /** Explicit user override latch aligned 1:1 with the 3-level IME lattice (Dimension D5). */
    public enum UserOverride {
        AUTO,
        PIN_DIRECT,
        PIN_BRIDGE,
        PIN_SHOW
    }

    /**
     * Pure trigger-agnostic semantic actions dispatched by shortcuts, floating button taps,
     * floating button long-presses, action menu items, or taskbar/toolbar buttons.
     */
    public enum ImeAction {
        TOGGLE_SOFT_UI(ACTION_TOGGLE_SOFT_UI),
        TOGGLE_BRIDGE(ACTION_TOGGLE_BRIDGE),
        SHOW_IME_PICKER(ACTION_IME_PICKER),
        SHOW_ACTION_MENU(ACTION_MENU),
        RESET_AUTO(ACTION_RESET_AUTO),
        NONE(ACTION_NONE);

        public final String id;

        ImeAction(String id) {
            this.id = id;
        }

        public static ImeAction fromId(String raw, ImeAction fallback) {
            if (raw != null) {
                String s = raw.trim().toLowerCase(Locale.US);
                for (ImeAction a : values()) {
                    if (a.id.equals(s)) return a;
                }
            }
            return fallback != null ? fallback : NONE;
        }
    }

    /** Effective resolved IME configuration after Global -> Display -> Per-App inheritance. */
    public static final class EffectiveImeConfig {
        public final String layoutMode;
        /** Touch auto-show threshold: {@link #AUTO_SHOW_FOCUS} / {@link #AUTO_SHOW_TAP} / {@link #AUTO_SHOW_MANUAL}. */
        public final String autoShow;
        public final String hwKbdMode;
        public final boolean hwKbdAutoShow;
        public final String floatingBtnMode;
        public final String dismissPolicy;

        /** Two-point shorthand: {@code true} = {@link #AUTO_SHOW_FOCUS}, {@code false} = {@link #AUTO_SHOW_MANUAL}. */
        public EffectiveImeConfig(String layoutMode, boolean showOnFocus,
                                  String hwKbdMode, boolean hwKbdAutoShow,
                                  String floatingBtnMode, String dismissPolicy) {
            this(layoutMode, showOnFocus ? AUTO_SHOW_FOCUS : AUTO_SHOW_MANUAL,
                hwKbdMode, hwKbdAutoShow, floatingBtnMode, dismissPolicy);
        }

        public EffectiveImeConfig(String layoutMode, String autoShow,
                                  String hwKbdMode, boolean hwKbdAutoShow,
                                  String floatingBtnMode, String dismissPolicy) {
            this.layoutMode = normalizeImeMode(layoutMode);
            this.autoShow = normalizeAutoShow(autoShow);
            this.hwKbdMode = ExternalDisplayLogic.normalizeHwKbdMode(hwKbdMode);
            this.hwKbdAutoShow = hwKbdAutoShow;
            this.floatingBtnMode = normalizeFloatingBtnMode(floatingBtnMode);
            this.dismissPolicy = normalizeDismissPolicy(dismissPolicy);
        }

        public static EffectiveImeConfig defaults() {
            return new EffectiveImeConfig(
                IME_MODE_RESIZE, true, ExternalDisplayLogic.HW_KBD_ANDROID_IME,
                false, DEFAULT_FLOATING_BTN_MODE, DEFAULT_IME_DISMISS_POLICY);
        }

        /** Touch: a focused editor alone is enough to show the soft keyboard. */
        public boolean showsOnFocus() {
            return AUTO_SHOW_FOCUS.equals(autoShow);
        }

        /** Touch: a tap inside the active editor is enough to show the soft keyboard. */
        public boolean showsOnEditTap() {
            return !AUTO_SHOW_MANUAL.equals(autoShow);
        }

        public boolean isAndroidImeHwKbd() {
            return ExternalDisplayLogic.HW_KBD_ANDROID_IME.equals(hwKbdMode);
        }

        public boolean isLayoutOverlay() {
            return isImeOverlay(layoutMode);
        }
    }

    /** Deterministic output of the 3-level orthogonal IME state machine. */
    public static final class ImeDecision {
        public final ImeLevel autoLevel;
        public final ImeLevel effectiveLevel;
        public final BindingState binding;
        public final SoftUiIntent softUi;
        public final FloatingBtnState floatingBtn;
        public final boolean layoutOverlay;

        public ImeDecision(ImeLevel autoLevel, ImeLevel effectiveLevel,
                           BindingState binding, SoftUiIntent softUi,
                           FloatingBtnState floatingBtn, boolean layoutOverlay) {
            this.autoLevel = autoLevel != null ? autoLevel : ImeLevel.DIRECT;
            this.effectiveLevel = effectiveLevel != null ? effectiveLevel : ImeLevel.DIRECT;
            this.binding = binding != null ? binding : BindingState.UNBOUND;
            this.softUi = this.binding == BindingState.UNBOUND ? SoftUiIntent.HIDE
                : (softUi != null ? softUi : SoftUiIntent.HIDE);
            this.floatingBtn = floatingBtn != null ? floatingBtn : FloatingBtnState.HIDDEN;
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
    /** Modular debug HUD section bitmask (BuildFlags.DEBUG only). */
    public static final int DEBUG_IME_MOD_FSM     = 1 << 0;
    public static final int DEBUG_IME_MOD_ANDROID = 1 << 1;
    public static final int DEBUG_IME_MOD_BUFFER  = 1 << 2;
    public static final int DEBUG_IME_MOD_EVENTS  = 1 << 3;
    public static final int DEBUG_IME_MOD_ALL     =
        DEBUG_IME_MOD_FSM | DEBUG_IME_MOD_ANDROID | DEBUG_IME_MOD_BUFFER | DEBUG_IME_MOD_EVENTS;

    /** Compact bitmask of internal IME controller & Android IMM state flags. */
    public static final int DBG_FLAG_WIN_FOCUS        = 1 << 0;
    public static final int DBG_FLAG_VIEW_FOCUS       = 1 << 1;
    public static final int DBG_FLAG_IC_OPEN          = 1 << 2;
    public static final int DBG_FLAG_IMM_ACTIVE       = 1 << 3;
    public static final int DBG_FLAG_IMM_ACCEPTING    = 1 << 4;
    public static final int DBG_FLAG_IMM_FULLSCREEN   = 1 << 5;
    public static final int DBG_FLAG_IME_INPUT_ACTIVE = 1 << 6;
    public static final int DBG_FLAG_WL_DIS_PENDING   = 1 << 7;
    public static final int DBG_FLAG_BINDING_DIRTY    = 1 << 8;
    public static final int DBG_FLAG_PEND_SYNC        = 1 << 9;
    public static final int DBG_FLAG_PEND_HIDE        = 1 << 10;
    public static final int DBG_FLAG_KEEP_FOCUS       = 1 << 11;
    public static final int DBG_FLAG_MEM_EDITOR       = 1 << 12;
    public static final int DBG_FLAG_PROVISIONAL      = 1 << 13;
    public static final int DBG_FLAG_SENT_PREEDIT     = 1 << 14;
    public static final int DBG_FLAG_DEF_RESTART      = 1 << 15;
    public static final int DBG_FLAG_PEND_BATCH_RST   = 1 << 16;

    public static String formatEditorInfoSummary(int inputType, int imeOptions) {
        int cls = inputType & 0x0000000F;
        int var = inputType & 0x00000FF0;
        String t;
        if (inputType == 0) {
            t = "NULL";
        } else if (cls == 2) {
            t = (var == 0x10) ? "NUM_PWD" : "NUM";
        } else if (cls == 3) {
            t = "PHONE";
        } else if (cls == 1) {
            if (var == 0x80) t = "PWD";
            else if (var == 0x10) t = "URI";
            else if (var == 0x20) t = "EMAIL";
            else if ((inputType & 0x00080000) != 0) t = "TEXT_NOSUG";
            else if ((inputType & 0x00020000) != 0) t = "TEXT_ML";
            else t = "TEXT";
        } else {
            t = "T0x" + Integer.toHexString(inputType);
        }
        int action = imeOptions & 0x000000FF;
        String opt;
        if ((imeOptions & 0x80000000) != 0) {
            opt = "ASCII";
        } else if (action == 2) {
            opt = "GO";
        } else if (action == 1) {
            opt = "NONE";
        } else {
            opt = "A" + action;
        }
        return t + "/" + opt;
    }

    public static String sanitizeDebugPreview(String raw, int maxChars) {
        if (raw == null || raw.isEmpty() || maxChars <= 0) return "";
        StringBuilder sb = new StringBuilder(Math.min(raw.length(), maxChars + 1));
        int n = 0;
        for (int i = 0; i < raw.length() && n < maxChars; i++) {
            char c = raw.charAt(i);
            if (c == '\n') sb.append("\\n");
            else if (c == '\r') sb.append("\\r");
            else if (c == '\t') sb.append("\\t");
            else if (c < 0x20) sb.append('?');
            else sb.append(c);
            n++;
        }
        if (raw.length() > maxChars) sb.append("..");
        return sb.toString();
    }

    public static String formatVirtualModMask(int mask) {
        if ((mask & ModifierRailLogic.MOD_MASK) == 0) return "";
        StringBuilder sb = new StringBuilder(4);
        if ((mask & ModifierRailLogic.MOD_CTRL) != 0) sb.append('C');
        if ((mask & ModifierRailLogic.MOD_ALT) != 0) sb.append('A');
        if ((mask & ModifierRailLogic.MOD_SHIFT) != 0) sb.append('S');
        if ((mask & ModifierRailLogic.MOD_SUPER) != 0) sb.append('M');
        return sb.toString();
    }

    public static final class ImeDebugSnapshot {
        public final int winId;
        public final GuestTarget target;
        public final ImeLevel autoLevel;
        public final ImeLevel effectiveLevel;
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
        public final int internalFlags;
        public final int imeSeq;
        public final int imeHint;
        public final int imePurpose;
        public final int imeInsetsBottomPx;
        public final String imeLabel;
        public final String editorInfoSummary;
        public final String composingPreview;
        public final int suppressedComposingLen;
        public final int batchDepth;
        public final int virtualModMask;
        public final String recentEvents;

        public ImeDebugSnapshot(int winId, GuestTarget target,
                                ImeLevel autoLevel, ImeLevel effectiveLevel,
                                UserOverride override,
                                BindingState binding, SoftUiIntent softUi,
                                boolean hwKeyboardActive, EffectiveImeConfig config,
                                boolean insetsVisible, int composingLen,
                                int surrLen, int surrCursor, int surrAnchor,
                                boolean cursorMonitorActive, boolean hasCursor,
                                int rawCurX, int rawCurY, int rawCurW, int rawCurH,
                                CursorAnchorRect mappedAnchor, RectBox mappedCursorBox,
                                RectBox tapZone, int effectiveApiLevel) {
            this(winId, target, autoLevel, effectiveLevel, override, binding, softUi,
                hwKeyboardActive, config, insetsVisible, composingLen,
                surrLen, surrCursor, surrAnchor, cursorMonitorActive, hasCursor,
                rawCurX, rawCurY, rawCurW, rawCurH, mappedAnchor, mappedCursorBox,
                tapZone, effectiveApiLevel, 0, 0, 0, 0, 0, "", "", "", 0, 0, 0, "");
        }

        public ImeDebugSnapshot(int winId, GuestTarget target,
                                ImeLevel autoLevel, ImeLevel effectiveLevel,
                                UserOverride override,
                                BindingState binding, SoftUiIntent softUi,
                                boolean hwKeyboardActive, EffectiveImeConfig config,
                                boolean insetsVisible, int composingLen,
                                int surrLen, int surrCursor, int surrAnchor,
                                boolean cursorMonitorActive, boolean hasCursor,
                                int rawCurX, int rawCurY, int rawCurW, int rawCurH,
                                CursorAnchorRect mappedAnchor, RectBox mappedCursorBox,
                                RectBox tapZone, int effectiveApiLevel,
                                int internalFlags, int imeSeq, int imeHint, int imePurpose,
                                int imeInsetsBottomPx, String imeLabel, String editorInfoSummary,
                                String composingPreview, int suppressedComposingLen,
                                int batchDepth, int virtualModMask, String recentEvents) {
            this.winId = winId;
            this.target = target != null ? target : GuestTarget.NONE;
            this.autoLevel = autoLevel != null ? autoLevel : ImeLevel.DIRECT;
            this.effectiveLevel = effectiveLevel != null ? effectiveLevel : ImeLevel.DIRECT;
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
            this.internalFlags = internalFlags;
            this.imeSeq = imeSeq;
            this.imeHint = imeHint;
            this.imePurpose = imePurpose;
            this.imeInsetsBottomPx = Math.max(0, imeInsetsBottomPx);
            this.imeLabel = imeLabel != null ? imeLabel : "";
            this.editorInfoSummary = editorInfoSummary != null ? editorInfoSummary : "";
            this.composingPreview = composingPreview != null ? composingPreview : "";
            this.suppressedComposingLen = Math.max(0, suppressedComposingLen);
            this.batchDepth = Math.max(0, batchDepth);
            this.virtualModMask = virtualModMask;
            this.recentEvents = recentEvents != null ? recentEvents : "";
        }

        private boolean hasFlag(int bit) { return (internalFlags & bit) != 0; }

        public String formatHudText() {
            return formatHudText(DEBUG_IME_MOD_FSM | DEBUG_IME_MOD_BUFFER);
        }

        public String formatHudText(int moduleMask) {
            int mask = moduleMask & DEBUG_IME_MOD_ALL;
            if (mask == 0) return "";
            StringBuilder sb = new StringBuilder(256);

            if ((mask & DEBUG_IME_MOD_FSM) != 0) {
                sb.append("IME ").append(shortTarget(target));
                if (winId > 0) sb.append(" #").append(winId);
                sb.append(" · HW:").append(hwKeyboardActive ? "Y" : "N");
                if (config != null) {
                    sb.append('(')
                      .append(config.isAndroidImeHwKbd() ? "ime" : "dir")
                      .append(config.hwKbdAutoShow ? "/autoShow" : "/pass")
                      .append("/btn:").append(config.floatingBtnMode)
                      .append('/').append(IME_DISMISS_LATCH.equals(config.dismissPolicy) ? "latch" : "reset")
                      .append(')');
                }
                if (imeSeq > 0 || imeHint != 0 || imePurpose != 0) {
                    sb.append(" · seq=").append(imeSeq)
                      .append(" ct=").append(imeHint).append('/').append(imePurpose);
                }
                sb.append('\n');
                sb.append("LVL:").append(effectiveLevel.name())
                  .append("(auto=").append(autoLevel.name())
                  .append(",ovr=").append(override.name()).append(')')
                  .append(" · L1:").append(shortBinding(binding))
                  .append(" · L2:").append(softUi.name())
                  .append("(ins=").append(insetsVisible ? '1' : '0').append(')');
                if (effectiveApiLevel > 0) {
                    sb.append(" · API:").append(effectiveApiLevel);
                }
                appendTransitionFlags(sb);
            }

            if ((mask & DEBUG_IME_MOD_ANDROID) != 0) {
                if (sb.length() > 0) sb.append('\n');
                sb.append("AND: ").append(!imeLabel.isEmpty() ? imeLabel : "?")
                  .append(" · imeH=").append(imeInsetsBottomPx).append("px")
                  .append(" · EI:").append(!editorInfoSummary.isEmpty() ? editorInfoSummary : "-");
                sb.append('\n');
                sb.append("SES: WF=").append(hasFlag(DBG_FLAG_WIN_FOCUS) ? '1' : '0')
                  .append(" VF=").append(hasFlag(DBG_FLAG_VIEW_FOCUS) ? '1' : '0')
                  .append(" IC=").append(hasFlag(DBG_FLAG_IC_OPEN) ? '1' : '0')
                  .append(" IMM=").append(hasFlag(DBG_FLAG_IMM_ACTIVE) ? '1' : '0')
                  .append(" ACC=").append(hasFlag(DBG_FLAG_IMM_ACCEPTING) ? '1' : '0')
                  .append(" FS=").append(hasFlag(DBG_FLAG_IMM_FULLSCREEN) ? '1' : '0')
                  .append(" ACT=").append(hasFlag(DBG_FLAG_IME_INPUT_ACTIVE) ? '1' : '0');
            }

            if ((mask & DEBUG_IME_MOD_BUFFER) != 0) {
                if (sb.length() > 0) sb.append('\n');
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
                  .append(" · PRE:").append(composingLen);
                if (!composingPreview.isEmpty()) {
                    sb.append('"').append(composingPreview).append('"');
                }
                if (hasFlag(DBG_FLAG_SENT_PREEDIT)) sb.append("(S)");
                sb.append(" · SURR:").append(surrLen);
                if (surrLen > 0) {
                    sb.append('(').append(surrCursor).append(':').append(surrAnchor).append(')');
                }
                String vm = formatVirtualModMask(virtualModMask);
                if (!vm.isEmpty()) sb.append(" · vMod:").append(vm);
                if (suppressedComposingLen > 0) sb.append(" · sup:").append(suppressedComposingLen);
                if (hasFlag(DBG_FLAG_DEF_RESTART)) sb.append(" · defRst");
                if (batchDepth > 0) sb.append(" · batch:").append(batchDepth);
                if (hasFlag(DBG_FLAG_PEND_BATCH_RST)) sb.append(" · bRst");
            }

            if ((mask & DEBUG_IME_MOD_EVENTS) != 0) {
                if (sb.length() > 0) sb.append('\n');
                sb.append("EVT: ").append(!recentEvents.isEmpty() ? recentEvents : "-");
            }

            return sb.toString();
        }

        private void appendTransitionFlags(StringBuilder sb) {
            int transMask = DBG_FLAG_WL_DIS_PENDING | DBG_FLAG_BINDING_DIRTY
                | DBG_FLAG_PEND_SYNC | DBG_FLAG_PEND_HIDE
                | DBG_FLAG_KEEP_FOCUS | DBG_FLAG_MEM_EDITOR | DBG_FLAG_PROVISIONAL;
            if ((internalFlags & transMask) == 0) return;
            sb.append(" [");
            boolean first = true;
            if (hasFlag(DBG_FLAG_WL_DIS_PENDING)) { sb.append("disPend"); first = false; }
            if (hasFlag(DBG_FLAG_BINDING_DIRTY)) { if (!first) sb.append(' '); sb.append("dirty"); first = false; }
            if (hasFlag(DBG_FLAG_PEND_SYNC)) { if (!first) sb.append(' '); sb.append("pSync"); first = false; }
            if (hasFlag(DBG_FLAG_PEND_HIDE)) { if (!first) sb.append(' '); sb.append("pHide"); first = false; }
            if (hasFlag(DBG_FLAG_KEEP_FOCUS)) { if (!first) sb.append(' '); sb.append("keepFoc"); first = false; }
            if (hasFlag(DBG_FLAG_MEM_EDITOR)) { if (!first) sb.append(' '); sb.append("memEd"); first = false; }
            if (hasFlag(DBG_FLAG_PROVISIONAL)) { if (!first) sb.append(' '); sb.append("prov"); }
            sb.append(']');
        }

        public String formatOverlayBadge() {
            StringBuilder sb = new StringBuilder(72);
            sb.append(shortTarget(target))
              .append(" · LVL:").append(effectiveLevel.name())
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
        if (IME_MODE_OVERLAY.equals(v)) return IME_MODE_OVERLAY;
        if (IME_MODE_PAN.equals(v)) return IME_MODE_PAN;
        return IME_MODE_RESIZE;
    }

    public static String normalizeImeModeOverride(String v) {
        if (IME_MODE_RESIZE.equals(v)) return IME_MODE_RESIZE;
        if (IME_MODE_OVERLAY.equals(v)) return IME_MODE_OVERLAY;
        if (IME_MODE_PAN.equals(v)) return IME_MODE_PAN;
        return "";
    }

    public static String resolveImeMode(String globalMode, String appOverride) {
        String ov = normalizeImeModeOverride(appOverride);
        return !ov.isEmpty() ? ov : normalizeImeMode(globalMode);
    }

    /** True for every layout that leaves the guest window size alone while the keyboard is up. */
    public static boolean isImeOverlay(String mode) {
        return IME_MODE_OVERLAY.equals(mode) || IME_MODE_PAN.equals(mode);
    }

    public static boolean isImePan(String mode) {
        return IME_MODE_PAN.equals(mode);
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

    public static String normalizeAutoShow(String raw) {
        String ov = normalizeAutoShowOverride(raw);
        return ov.isEmpty() ? DEFAULT_AUTO_SHOW : ov;
    }

    /**
     * Normalizes an auto-show threshold override ("" = inherit). The former two-state values
     * migrate as {@code on -> focus} and {@code off -> tap}: "off" used to keep a tap near the
     * text cursor as the way to summon the keyboard, which is what {@code tap} formalizes.
     */
    public static String normalizeAutoShowOverride(String raw) {
        if (raw == null) return "";
        String s = raw.trim().toLowerCase(Locale.US);
        if (AUTO_SHOW_FOCUS.equals(s) || AUTO_POPUP_ON.equals(s)) return AUTO_SHOW_FOCUS;
        if (AUTO_SHOW_TAP.equals(s) || AUTO_POPUP_OFF.equals(s)) return AUTO_SHOW_TAP;
        if (AUTO_SHOW_MANUAL.equals(s)) return AUTO_SHOW_MANUAL;
        return "";
    }

    public static String resolveAutoShow(String globalAutoShow, String appOverride,
                                         boolean legacyDisableAutoIme) {
        String ov = normalizeAutoShowOverride(appOverride);
        if (!ov.isEmpty()) return ov;
        if (legacyDisableAutoIme) return AUTO_SHOW_TAP;
        return normalizeAutoShow(globalAutoShow);
    }

    /** Global migration from the former boolean "auto popup" preference. */
    public static String migrateLegacyAutoShow(boolean hasNewKey, String newVal,
                                               boolean hasLegacyKey, boolean legacyAutoPopup) {
        if (hasNewKey) return normalizeAutoShow(newVal);
        if (hasLegacyKey && !legacyAutoPopup) return AUTO_SHOW_TAP;
        return DEFAULT_AUTO_SHOW;
    }

    public static boolean resolveHwKbdAutoShow(boolean globalAutoShow, String appOverride) {
        String ov = normalizeAutoPopupOverride(appOverride);
        if (AUTO_POPUP_ON.equals(ov)) return true;
        if (AUTO_POPUP_OFF.equals(ov)) return false;
        return globalAutoShow;
    }

    public static String normalizeFloatingBtnMode(String raw) {
        if (raw == null) return DEFAULT_FLOATING_BTN_MODE;
        String s = raw.trim().toLowerCase(Locale.US);
        if (FLOATING_BTN_ALWAYS.equals(s)) return FLOATING_BTN_ALWAYS;
        if (FLOATING_BTN_NEVER.equals(s)) return FLOATING_BTN_NEVER;
        return FLOATING_BTN_AUTO;
    }

    public static String normalizeFloatingBtnModeOverride(String raw) {
        if (raw == null) return "";
        String s = raw.trim().toLowerCase(Locale.US);
        if (FLOATING_BTN_AUTO.equals(s)) return FLOATING_BTN_AUTO;
        if (FLOATING_BTN_ALWAYS.equals(s)) return FLOATING_BTN_ALWAYS;
        if (FLOATING_BTN_NEVER.equals(s)) return FLOATING_BTN_NEVER;
        return "";
    }

    public static String resolveFloatingBtnMode(String globalMode, String appOverride) {
        String ov = normalizeFloatingBtnModeOverride(appOverride);
        return !ov.isEmpty() ? ov : normalizeFloatingBtnMode(globalMode);
    }

    public static String normalizeFloatingBtnAction(String raw, String fallback) {
        String fb = (fallback != null && !fallback.isEmpty()) ? fallback : ACTION_NONE;
        if (raw == null) return fb;
        String s = raw.trim().toLowerCase(Locale.US);
        if (ACTION_TOGGLE_SOFT_UI.equals(s)
                || ACTION_TOGGLE_BRIDGE.equals(s)
                || ACTION_IME_PICKER.equals(s)
                || ACTION_MENU.equals(s)
                || ACTION_NONE.equals(s)) {
            return s;
        }
        return fb;
    }

    public static String normalizeFloatingBtnTapAction(String raw) {
        return normalizeFloatingBtnAction(raw, DEFAULT_FLOATING_BTN_TAP_ACTION);
    }

    public static String normalizeFloatingBtnLongPressAction(String raw) {
        return normalizeFloatingBtnAction(raw, DEFAULT_FLOATING_BTN_LONG_PRESS_ACTION);
    }

    /** Lossless global migration from legacy 3-way hwKbdImeWindowMode (off/manual/auto). */
    public static boolean migrateLegacyHwKbdAutoShow(boolean hasNewKey, boolean newVal,
                                                     boolean hasLegacyKey, String legacyWinMode) {
        if (hasNewKey) return newVal;
        if (hasLegacyKey) {
            return HW_KBD_IME_WIN_AUTO.equals(normalizeHwKbdImeWindowMode(legacyWinMode));
        }
        return false;
    }

    /**
     * Legacy {@code manual} and {@code auto} both kept an on-screen IME button while a hardware
     * keyboard was attached ({@code auto} for X11 / non-text-input windows, which have no other
     * on-screen way to summon the IME window), so both migrate to {@link #FLOATING_BTN_ALWAYS};
     * {@link #FLOATING_BTN_AUTO} would hide the button whenever a hardware keyboard is present.
     */
    public static String migrateLegacyFloatingBtnMode(boolean hasNewKey, String newVal,
                                                      boolean hasLegacyKey, String legacyWinMode) {
        if (hasNewKey) return normalizeFloatingBtnMode(newVal);
        if (hasLegacyKey && legacyWinModeKeptButton(normalizeHwKbdImeWindowMode(legacyWinMode))) {
            return FLOATING_BTN_ALWAYS;
        }
        return DEFAULT_FLOATING_BTN_MODE;
    }

    private static boolean legacyWinModeKeptButton(String normalizedLegacyWinMode) {
        return HW_KBD_IME_WIN_MANUAL.equals(normalizedLegacyWinMode)
            || HW_KBD_IME_WIN_AUTO.equals(normalizedLegacyWinMode);
    }

    /** Lossless per-app migration from legacy hwKbdImeWindowMode override. */
    public static String migrateLegacyAppHwKbdAutoShow(String explicitOverride, String legacyWinOverride) {
        String norm = normalizeAutoPopupOverride(explicitOverride);
        if (!norm.isEmpty()) return norm;
        String leg = normalizeHwKbdImeWindowModeOverride(legacyWinOverride);
        if (HW_KBD_IME_WIN_AUTO.equals(leg)) return AUTO_POPUP_ON;
        if (HW_KBD_IME_WIN_OFF.equals(leg) || HW_KBD_IME_WIN_MANUAL.equals(leg)) return AUTO_POPUP_OFF;
        return "";
    }

    public static String migrateLegacyAppFloatingBtnMode(String explicitOverride, String legacyWinOverride) {
        String norm = normalizeFloatingBtnModeOverride(explicitOverride);
        if (!norm.isEmpty()) return norm;
        String leg = normalizeHwKbdImeWindowModeOverride(legacyWinOverride);
        if (legacyWinModeKeptButton(leg)) return FLOATING_BTN_ALWAYS;
        return "";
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
     * Computes the baseline automatic IME level ({@link ImeLevel}) before user overrides.
     * On touch screens without a physical keyboard, the lattice collapses to {DIRECT, SHOW}.
     * With a physical keyboard attached, all 3 levels {DIRECT, BRIDGE, SHOW} are reachable.
     */
    public static ImeLevel computeAutoLevel(GuestTarget target,
                                            boolean hwKeyboardActive,
                                            EffectiveImeConfig cfg) {
        GuestTarget t = target != null ? target : GuestTarget.NONE;
        if (t == GuestTarget.NONE) return ImeLevel.DIRECT;
        EffectiveImeConfig c = cfg != null ? cfg : EffectiveImeConfig.defaults();

        if (!hwKeyboardActive) {
            if (t == GuestTarget.WL_TEXT_ACTIVE || t == GuestTarget.X11_EXT_XIM) {
                return c.showsOnFocus() ? ImeLevel.SHOW : ImeLevel.DIRECT;
            }
            return ImeLevel.DIRECT;
        }

        if (!c.isAndroidImeHwKbd()) {
            return ImeLevel.DIRECT;
        }
        switch (t) {
            case WL_TEXT_ACTIVE:
            case X11_EXT_XIM:
                return c.hwKbdAutoShow ? ImeLevel.SHOW : ImeLevel.BRIDGE;
            case WL_TEXT_SUPPRESSED:
            case X11_XTEST:
                return ImeLevel.BRIDGE;
            case WL_TEXT_IDLE:
            case WL_NO_PROTOCOL:
            default:
                return ImeLevel.DIRECT;
        }
    }

    public static ImeLevel resolveEffectiveLevel(ImeLevel autoLevel, UserOverride override) {
        UserOverride ov = override != null ? override : UserOverride.AUTO;
        switch (ov) {
            case PIN_DIRECT: return ImeLevel.DIRECT;
            case PIN_BRIDGE: return ImeLevel.BRIDGE;
            case PIN_SHOW:   return ImeLevel.SHOW;
            case AUTO:
            default:         return autoLevel != null ? autoLevel : ImeLevel.DIRECT;
        }
    }

    public static BindingState resolveBindingForLevel(GuestTarget target, ImeLevel level) {
        if (target == null || target == GuestTarget.NONE
                || level == null || level == ImeLevel.DIRECT) {
            return BindingState.UNBOUND;
        }
        switch (target) {
            case WL_TEXT_ACTIVE:
            case WL_TEXT_SUPPRESSED:
                return BindingState.BOUND_WAYLAND;
            case X11_EXT_XIM:
                return BindingState.BOUND_X11_XIM;
            case X11_XTEST:
                return BindingState.BOUND_X11_XTEST;
            case WL_TEXT_IDLE:
            case WL_NO_PROTOCOL:
            default:
                return BindingState.BOUND_RAW_ASCII;
        }
    }

    public static SoftUiIntent resolveSoftUiForLevel(ImeLevel level) {
        if (level == ImeLevel.SHOW) return SoftUiIntent.SHOW;
        if (level == ImeLevel.BRIDGE) return SoftUiIntent.PASSIVE;
        return SoftUiIntent.HIDE;
    }

    /**
     * Pure deterministic evaluator mapping (GuestTarget, HostContext, EffectiveImeConfig,
     * UserOverride, imeWindowVisible) to the 3-level lattice, L1/L2 outputs, and orthogonal
     * floating-button state.
     */
    public static ImeDecision evaluate(GuestTarget target,
                                       boolean hwKeyboardActive,
                                       EffectiveImeConfig cfg,
                                       UserOverride override,
                                       boolean imeWindowVisible) {
        EffectiveImeConfig c = cfg != null ? cfg : EffectiveImeConfig.defaults();
        boolean overlay = c.isLayoutOverlay();
        GuestTarget t = target != null ? target : GuestTarget.NONE;
        UserOverride ov = override != null ? override : UserOverride.AUTO;

        if (t == GuestTarget.NONE) {
            return new ImeDecision(ImeLevel.DIRECT, ImeLevel.DIRECT,
                BindingState.UNBOUND, SoftUiIntent.HIDE, FloatingBtnState.HIDDEN, overlay);
        }

        ImeLevel autoLevel = computeAutoLevel(t, hwKeyboardActive, c);
        ImeLevel effLevel = resolveEffectiveLevel(autoLevel, ov);
        BindingState binding = resolveBindingForLevel(t, effLevel);
        SoftUiIntent softUi = resolveSoftUiForLevel(effLevel);

        boolean showBtn;
        if (FLOATING_BTN_NEVER.equals(c.floatingBtnMode)) {
            showBtn = false;
        } else if (FLOATING_BTN_ALWAYS.equals(c.floatingBtnMode)) {
            showBtn = true;
        } else {
            /* FLOATING_BTN_AUTO: shown on touch when needed; hidden when hw keyboard attached. */
            if (!hwKeyboardActive) {
                showBtn = !c.showsOnEditTap()
                    || t == GuestTarget.WL_NO_PROTOCOL
                    || t == GuestTarget.X11_XTEST
                    || ov == UserOverride.PIN_DIRECT
                    || (t == GuestTarget.WL_TEXT_IDLE && ov == UserOverride.PIN_SHOW);
            } else {
                showBtn = false;
            }
        }

        FloatingBtnState btnState;
        if (!showBtn) {
            btnState = FloatingBtnState.HIDDEN;
        } else if (!binding.isBound()) {
            btnState = FloatingBtnState.DIRECT;
        } else if (imeWindowVisible || (effLevel == ImeLevel.SHOW && ov == UserOverride.PIN_SHOW)) {
            btnState = FloatingBtnState.SHOW;
        } else {
            btnState = FloatingBtnState.BRIDGE;
        }

        return new ImeDecision(autoLevel, effLevel, binding, softUi, btnState, overlay);
    }

    /**
     * Pure trigger-agnostic state transition for semantic {@link ImeAction}s.
     *
     * <ul>
     *   <li>{@link ImeAction#TOGGLE_BRIDGE}: toggles L1 channel (0 <-> 1 on hwKbd without autoShow;
     *       0 <-> 2 on touch or hwKbd with autoShow).</li>
     *   <li>{@link ImeAction#TOGGLE_SOFT_UI}: toggles L2 soft keyboard panel (<2 <-> 2), hiding back
     *       to BRIDGE (when autoLevel >= BRIDGE) or DIRECT (when autoLevel == DIRECT) without
     *       breaking an active physical-keyboard IME bridge.</li>
     *   <li>{@link ImeAction#RESET_AUTO}: clears any active override back to AUTO.</li>
     *   <li>Non-FSM actions ({@link ImeAction#SHOW_IME_PICKER}, {@link ImeAction#SHOW_ACTION_MENU},
     *       {@link ImeAction#NONE}) leave {@code current} unchanged.</li>
     * </ul>
     */
    public static UserOverride nextOverrideOnAction(UserOverride current,
                                                    ImeAction action,
                                                    GuestTarget target,
                                                    boolean hwKeyboardActive,
                                                    EffectiveImeConfig cfg,
                                                    boolean imeWindowVisible) {
        GuestTarget t = target != null ? target : GuestTarget.NONE;
        if (t == GuestTarget.NONE) return UserOverride.AUTO;
        UserOverride cur = current != null ? current : UserOverride.AUTO;
        ImeAction act = action != null ? action : ImeAction.NONE;
        if (act == ImeAction.RESET_AUTO) return UserOverride.AUTO;
        if (act == ImeAction.SHOW_IME_PICKER || act == ImeAction.SHOW_ACTION_MENU || act == ImeAction.NONE) {
            return cur;
        }

        EffectiveImeConfig c = cfg != null ? cfg : EffectiveImeConfig.defaults();
        ImeLevel autoLevel = computeAutoLevel(t, hwKeyboardActive, c);
        ImeLevel effLevel = resolveEffectiveLevel(autoLevel, cur);

        if (act == ImeAction.TOGGLE_BRIDGE) {
            if (effLevel == ImeLevel.DIRECT) {
                if (autoLevel != ImeLevel.DIRECT) {
                    return UserOverride.AUTO;
                }
                if (!hwKeyboardActive || (c.isAndroidImeHwKbd() && c.hwKbdAutoShow)) {
                    return UserOverride.PIN_SHOW;
                }
                return UserOverride.PIN_BRIDGE;
            }
            /* effLevel is BRIDGE or SHOW -> unbind back to DIRECT */
            return autoLevel == ImeLevel.DIRECT ? UserOverride.AUTO : UserOverride.PIN_DIRECT;
        }

        /* act == ImeAction.TOGGLE_SOFT_UI */
        boolean softShowing = imeWindowVisible || (effLevel == ImeLevel.SHOW && cur == UserOverride.PIN_SHOW);
        if (!softShowing) {
            return autoLevel == ImeLevel.SHOW ? UserOverride.AUTO : UserOverride.PIN_SHOW;
        }
        /* Soft keyboard / IME panel is currently showing -> dismiss L2 without breaking L1 bridge */
        if (autoLevel == ImeLevel.SHOW) {
            return UserOverride.PIN_BRIDGE;
        }
        return UserOverride.AUTO;
    }

    /**
     * Classifies a settled tap on guest content as an "edit tap": the user touched inside the
     * active editor. Evidence, strongest first: the client answered the tap on its text-input
     * (re-sent {@code enable} / reported a user-caused change), or the tap landed near the
     * caret the client reports. Clients that give us nothing to locate the caret with
     * (terminals, no surrounding text and no cursor rectangle) get the benefit of the doubt.
     */
    public static boolean isEditTap(boolean editorActive,
                                    boolean clientRespondedSinceTapDown,
                                    boolean tapNearCursor,
                                    boolean canLocateCursor,
                                    boolean terminalPurpose) {
        if (!editorActive) return false;
        return clientRespondedSinceTapDown || tapNearCursor || terminalPurpose || !canLocateCursor;
    }

    /**
     * Whether an edit tap (see {@link #isEditTap}) should bring up the soft keyboard. It is a
     * show request strictly weaker than the host triggers: it never overrides an explicit
     * {@link UserOverride#PIN_DIRECT} latch and is ignored when the configured threshold is
     * above "tap" (touch: {@link #AUTO_SHOW_MANUAL}; hardware keyboard: IME-window auto-show off).
     */
    public static boolean shouldShowOnEditTap(UserOverride current,
                                              GuestTarget target,
                                              boolean hwKeyboardActive,
                                              EffectiveImeConfig cfg,
                                              boolean imeWindowVisible) {
        if (imeWindowVisible) return false;
        if (target != GuestTarget.WL_TEXT_ACTIVE && target != GuestTarget.X11_EXT_XIM) return false;
        if (current == UserOverride.PIN_DIRECT) return false;
        EffectiveImeConfig c = cfg != null ? cfg : EffectiveImeConfig.defaults();
        if (hwKeyboardActive) return c.isAndroidImeHwKbd() && c.hwKbdAutoShow;
        return c.showsOnEditTap();
    }

    /**
     * State transition for an edit tap accepted by {@link #shouldShowOnEditTap}: reach
     * {@link ImeLevel#SHOW} with the weakest override that does so (drop a dismissal latch when
     * the automatic level already is SHOW, otherwise pin SHOW for this editor session).
     */
    public static UserOverride nextOverrideOnEditTap(UserOverride current,
                                                     GuestTarget target,
                                                     boolean hwKeyboardActive,
                                                     EffectiveImeConfig cfg,
                                                     boolean imeWindowVisible) {
        UserOverride cur = current != null ? current : UserOverride.AUTO;
        if (!shouldShowOnEditTap(cur, target, hwKeyboardActive, cfg, imeWindowVisible)) return cur;
        return computeAutoLevel(target, hwKeyboardActive, cfg) == ImeLevel.SHOW
            ? UserOverride.AUTO : UserOverride.PIN_SHOW;
    }

    public static UserOverride nextOverrideOnWindowChanged(UserOverride current,
                                                           String dismissPolicy,
                                                           boolean hwKeyboardActive) {
        UserOverride cur = current != null ? current : UserOverride.AUTO;
        if (cur == UserOverride.PIN_SHOW) return UserOverride.AUTO;
        if (cur == UserOverride.PIN_DIRECT) {
            return IME_DISMISS_LATCH.equals(normalizeDismissPolicy(dismissPolicy))
                ? UserOverride.PIN_DIRECT : UserOverride.AUTO;
        }
        if (cur == UserOverride.PIN_BRIDGE) {
            if (!hwKeyboardActive) return UserOverride.AUTO;
            return IME_DISMISS_LATCH.equals(normalizeDismissPolicy(dismissPolicy))
                ? UserOverride.PIN_BRIDGE : UserOverride.AUTO;
        }
        return UserOverride.AUTO;
    }

    public static UserOverride nextOverrideOnTextInputEnable(UserOverride current,
                                                             String dismissPolicy,
                                                             boolean isFreshEnable,
                                                             boolean hwKeyboardActive) {
        UserOverride cur = current != null ? current : UserOverride.AUTO;
        if (!isFreshEnable) return cur;
        if (cur == UserOverride.PIN_DIRECT
                && IME_DISMISS_AUTO_RESET.equals(normalizeDismissPolicy(dismissPolicy))) {
            return UserOverride.AUTO;
        }
        if (cur == UserOverride.PIN_BRIDGE
                && (!hwKeyboardActive || IME_DISMISS_AUTO_RESET.equals(normalizeDismissPolicy(dismissPolicy)))) {
            return UserOverride.AUTO;
        }
        return cur;
    }

    public static UserOverride nextOverrideOnHwKeyboardChanged(UserOverride current,
                                                               boolean wasHwKbd,
                                                               boolean nowHwKbd) {
        UserOverride cur = current != null ? current : UserOverride.AUTO;
        if (wasHwKbd && !nowHwKbd) {
            /* Never trap a touch-only user in PIN_DIRECT / PIN_BRIDGE after detaching a physical keyboard. */
            return UserOverride.AUTO;
        }
        if (!wasHwKbd && nowHwKbd && (cur == UserOverride.PIN_SHOW || cur == UserOverride.PIN_BRIDGE)) {
            return UserOverride.AUTO;
        }
        return cur;
    }

    public static UserOverride nextOverrideOnImeInsetsHidden(UserOverride current,
                                                             boolean hwKeyboardActive,
                                                             boolean wasSoftVisible) {
        UserOverride cur = current != null ? current : UserOverride.AUTO;
        if (cur == UserOverride.PIN_SHOW && (!hwKeyboardActive || wasSoftVisible)) {
            return UserOverride.AUTO;
        }
        return cur;
    }

    /**
     * The soft keyboard disappearing is a <em>user dismissal</em> (Back key, the IME's own hide
     * button) only when nothing else explains it: the host window still holds focus (a focus
     * loss hides the IME by itself) and the FSM still wanted it shown (so the hide was not ours).
     */
    public static boolean isUserSoftUiDismissal(boolean windowFocused, SoftUiIntent wantedSoftUi) {
        return windowFocused && wantedSoftUi == SoftUiIntent.SHOW;
    }

    /**
     * Override transition when the soft keyboard has gone away. On top of
     * {@link #nextOverrideOnImeInsetsHidden} (which releases {@code PIN_SHOW}), a touch-screen
     * user dismissal that would otherwise fall back to an auto level of {@code SHOW} is recorded
     * as {@code PIN_BRIDGE}: the editor stays bound but the keyboard stays down until evidence
     * at least as strong as the dismissal arrives (a fresh editor focus, an edit tap, a host
     * trigger, or a window change). Android window focus bouncing (notification shade, dialogs)
     * is not such evidence. With a hardware keyboard the "soft UI" is a candidate bar that IMEs
     * hide on their own, so its disappearance says nothing about the user's intent.
     */
    public static UserOverride nextOverrideOnSoftUiHidden(UserOverride current,
                                                          GuestTarget target,
                                                          boolean hwKeyboardActive,
                                                          EffectiveImeConfig cfg,
                                                          boolean userDismissed) {
        UserOverride next = nextOverrideOnImeInsetsHidden(current, hwKeyboardActive, true);
        if (userDismissed && !hwKeyboardActive && next == UserOverride.AUTO
                && computeAutoLevel(target, false, cfg) == ImeLevel.SHOW) {
            return UserOverride.PIN_BRIDGE;
        }
        return next;
    }

    /** A keyboard hide followed this quickly by a re-show, with no touch in between, is a bounce. */
    public static final long RESIZE_BOUNCE_WINDOW_MS = 400L;
    /** Bounces of one app before the layout hint is offered (a single one can be a coincidence). */
    public static final int LAYOUT_HINT_MIN_BOUNCES = 2;

    /**
     * Detects the resize-layout feedback loop: the editor was disabled (e.g. the user opened an
     * in-window menu), the soft keyboard hid, the window grew back, the client reacted to that
     * resize by closing its transient UI and re-focusing the editor, and the keyboard showed
     * again. The signature is a fresh enable that shows the keyboard shortly after a
     * disable-caused hide with no user touch in between. Only the resize layout has this loop,
     * and only the touch soft keyboard resizes the window.
     */
    public static boolean isResizeLayoutBounce(boolean layoutOverlay,
                                               boolean hwKeyboardActive,
                                               boolean reshown,
                                               boolean userTouchedSinceHide,
                                               long msSinceDisableHide) {
        return !layoutOverlay && !hwKeyboardActive && reshown && !userTouchedSinceHide
            && msSinceDisableHide >= 0L && msSinceDisableHide <= RESIZE_BOUNCE_WINDOW_MS;
    }

    /** Whether to offer the "use Overlay layout for this app" hint after a detected bounce. */
    public static boolean shouldShowLayoutHint(boolean sessionMuted,
                                               boolean alreadyShownForApp,
                                               boolean hintShowing,
                                               boolean hasAppIdentity,
                                               int bounceCount) {
        return !sessionMuted && !alreadyShownForApp && !hintShowing && hasAppIdentity
            && bounceCount >= LAYOUT_HINT_MIN_BOUNCES;
    }

    /**
     * Returns true when a printable physical-keyboard key entering a bound Android IME
     * should proactively request the IME window because the user enabled the host auto-show
     * compatibility workaround (e.g. for Xime) and the IME window is currently hidden.
     * Never triggers when L1 is UNBOUND (DIRECT / PIN_DIRECT) or when the workaround is off.
     */
    public static boolean shouldAutoShowOnHwTyping(boolean hwKeyboardActive,
                                                   EffectiveImeConfig cfg,
                                                   BindingState binding,
                                                   boolean imeInsetsVisible) {
        if (!hwKeyboardActive || cfg == null || binding == null) return false;
        return cfg.hwKbdAutoShow && binding.isBound() && !imeInsetsVisible;
    }

    /**
     * An Activity that does not currently hold Android window focus must never call
     * {@code showSoftInput}, {@code hideSoftInput}, or {@code restartInput}.
     * Otherwise, an unfocused host tears down foreground IME-owned dialogs (e.g. Fcitx5 / Gboard
     * language switchers or clipboard popups) or fights another newly focused app's IME window.
     */
    public static boolean canMutatePlatformIme(boolean hasWindowFocus) {
        return hasWindowFocus;
    }

    /**
     * Returns true when a resumed host losing Android window focus should preserve guest Wayland
     * keyboard/text-input focus across the transient focus loss (for example while an IME-owned
     * language-switcher dialog or system IME picker holds window focus).
     * Releasing Wayland focus immediately would emit {@code zwp_text_input_v3.leave} /
     * {@code wl_keyboard.leave}, blurring Linux editors, dismissing popups, and causing Android's
     * {@code HIDE_SAME_WINDOW_FOCUSED_WITHOUT_EDITOR} bounce when focus returns.
     */
    public static boolean shouldPreserveGuestFocusOnWindowFocusLost(boolean resumed,
                                                                    boolean imeBound,
                                                                    boolean imeInsetsVisible,
                                                                    boolean immActive) {
        return resumed && imeBound && (imeInsetsVisible || immActive);
    }

    /**
     * Returns true when guest Wayland focus that was preserved across a transient window-focus
     * loss should now be released because Android deactivated our IME client while the host
     * Activity remained unfocused (e.g. user tapped another split-screen/freeform app).
     * Note: switching IMEs ({@code MSG_UNBIND}) keeps {@code immActive == true}, so guest focus
     * remains preserved across IME switches.
     */
    public static boolean shouldReleaseDeferredGuestFocus(boolean guestFocusPreserved,
                                                          boolean hasWindowFocus,
                                                          boolean immActive) {
        return guestFocusPreserved && !hasWindowFocus && !immActive;
    }

    /**
     * Returns true when a resumed host regaining Android window focus (e.g. switching between
     * split-screen/freeform windows) should synchronously re-arm its Wayland editor binding
     * inside {@code Activity.onWindowFocusChanged(true)} — right before Android's
     * {@code ImeFocusController.onPostWindowFocus()} queries {@code onCheckIsTextEditor()} —
     * so Android IMMS receives a valid {@code EditorInfo} atomically and never drops/bounces
     * the soft keyboard or twitches the Resize viewport while awaiting Wayland's async
     * {@code zwp_text_input_v3.enable} round-trip.
     */
    public static boolean shouldProvisionalRebindOnFocusGain(boolean resumed,
                                                             boolean hadWaylandEditorBeforeFocusLoss,
                                                             boolean wlEnabled,
                                                             boolean hwKeyboardActive,
                                                             EffectiveImeConfig cfg,
                                                             UserOverride override) {
        if (!resumed || !hadWaylandEditorBeforeFocusLoss || wlEnabled) return false;
        ImeDecision dec = evaluate(
            GuestTarget.WL_TEXT_ACTIVE, hwKeyboardActive, cfg, override, false);
        return dec.binding == BindingState.BOUND_WAYLAND;
    }

    /**
     * A provisional rebind (see {@link #shouldProvisionalRebindOnFocusGain}) is only a guess that
     * the Linux editor survived the focus loss. It is confirmed by the client's next
     * {@code zwp_text_input_v3.enable}; if the client closed the editor while unfocused it sends
     * neither enable nor disable, so no event would ever correct the guess. Returns true when the
     * guess must be revoked because the compositor reports no enabled text input for the window
     * at a moment the binding is actually being used (an IME write or a settled tap).
     */
    public static boolean shouldRevokeProvisionalBind(boolean provisionalBind,
                                                      boolean clientTextInputActive) {
        return provisionalBind && !clientTextInputActive;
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
     * receives it.
     * <p>The Android IME is part of the key path only while L1 is bound. When it is UNBOUND
     * (level DIRECT) every hardware key bypasses it: an IME session stays attached to the view
     * with a null editor, and IMEs such as Fcitx5 still consume physical keys there (re-showing
     * their own window and composing into a connection that does not exist).
     * <p>While bound, only Ctrl/Alt/Meta shortcuts, Shift+Space, and forced pre-IME keys (plus
     * paired repeat/UP of already-intercepted DOWN keys) are protected from the IME, preserving
     * bare Shift EN/CN toggles and active CJK composition. Virtual keyboards, system keys, and
     * gamepads are never intercepted.
     */
    public static boolean shouldInterceptKeyPreIme(boolean imeBound,
                                                   boolean isVirtualKeyboard,
                                                   boolean isSystemKey,
                                                   boolean isGamepadSource,
                                                   boolean imeComposing,
                                                   boolean hasCtrlAltMeta,
                                                   boolean isShiftSpace,
                                                   boolean forcePreImeKey,
                                                   boolean trackedPreImeDown) {
        if (isVirtualKeyboard || isSystemKey || isGamepadSource) return false;
        if (!imeBound) return true;
        if (trackedPreImeDown) return true;
        if (imeComposing) return false;
        return hasCtrlAltMeta || isShiftSpace || forcePreImeKey;
    }

    /**
     * Returns true when a bare horizontal navigation key (Left/Right/Home/End) should bypass
     * a hidden Android IME in {@code onKeyPreIme()} and go straight to Linux.
     * Fires only when exact IME visibility is available (API >= 30), no IME window/candidate bar
     * is visible, and no preedit composition is active — preventing invisible IME states
     * (such as Xime's hidden clipboard-suggestion mode) from swallowing cursor movement while
     * keeping candidate navigation intact whenever any IME bar is visible.
     */
    public static boolean shouldBypassHiddenImeForNavKey(boolean optInEnabled,
                                                         boolean isNavKey,
                                                         boolean hasExactImeVisibility,
                                                         boolean imeInsetsVisible,
                                                         boolean imeComposing) {
        return optInEnabled && isNavKey && hasExactImeVisibility && !imeInsetsVisible && !imeComposing;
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
