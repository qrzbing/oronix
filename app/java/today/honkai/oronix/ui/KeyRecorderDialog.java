package today.honkai.oronix.ui;

import android.app.Activity;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import today.honkai.oronix.I18n;
import today.honkai.oronix.S;
import today.honkai.oronix.input.KeyBridgeClient;
import today.honkai.oronix.input.KeyBridgeHost;
import today.honkai.oronix.input.KeyBridgeLogic;
import today.honkai.oronix.input.KeybindingLogic;
import today.honkai.oronix.input.WaylandKeyboardController;

/**
 * Modal key-chord recorder dialog built on {@link UiKit.StyledDialog}.
 * Supports live physical keyboard chord capture (honoring active physical key remaps),
 * live OEM system-shortcut hijack detection, conflict/warning validation feedback,
 * and one-tap recommended safe presets.
 */
final class KeyRecorderDialog implements KeyBridgeHost {
    private static final long HIJACK_MOD_HOLD_MIN_MS = 180L;
    private static final Typeface MONO_BOLD = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD);

    private static final class FlowChipLayout extends ViewGroup {
        private final int hGapPx;
        private final int vGapPx;

        FlowChipLayout(Context ctx, int hGapDp, int vGapDp) {
            super(ctx);
            this.hGapPx = UiKit.dp(ctx, hGapDp);
            this.vGapPx = UiKit.dp(ctx, vGapDp);
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            int maxW = MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.UNSPECIFIED
                ? Integer.MAX_VALUE : MeasureSpec.getSize(widthMeasureSpec);
            int padL = getPaddingLeft();
            int padT = getPaddingTop();
            int padR = getPaddingRight();
            int padB = getPaddingBottom();
            int innerMaxW = maxW == Integer.MAX_VALUE ? Integer.MAX_VALUE : Math.max(0, maxW - padL - padR);

            int curX = 0;
            int curY = 0;
            int rowH = 0;
            int maxRowW = 0;
            int childWSpec = innerMaxW == Integer.MAX_VALUE
                ? MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
                : MeasureSpec.makeMeasureSpec(innerMaxW, MeasureSpec.AT_MOST);
            int childHSpec = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED);

            int count = getChildCount();
            for (int i = 0; i < count; i++) {
                View child = getChildAt(i);
                if (child.getVisibility() == View.GONE) continue;
                child.measure(childWSpec, childHSpec);
                int cw = child.getMeasuredWidth();
                int ch = child.getMeasuredHeight();
                if (curX > 0 && curX + hGapPx + cw > innerMaxW) {
                    maxRowW = Math.max(maxRowW, curX);
                    curY += rowH + vGapPx;
                    curX = 0;
                    rowH = 0;
                }
                if (curX > 0) curX += hGapPx;
                curX += cw;
                rowH = Math.max(rowH, ch);
            }
            maxRowW = Math.max(maxRowW, curX);
            int totalH = padT + curY + rowH + padB;
            int totalW = (MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.EXACTLY)
                ? MeasureSpec.getSize(widthMeasureSpec)
                : Math.min(maxW, padL + maxRowW + padR);
            setMeasuredDimension(totalW, resolveSize(totalH, heightMeasureSpec));
        }

        @Override
        protected void onLayout(boolean changed, int l, int t, int r, int b) {
            int padL = getPaddingLeft();
            int padT = getPaddingTop();
            int innerMaxW = Math.max(0, (r - l) - padL - getPaddingRight());
            int curX = 0;
            int curY = 0;
            int rowH = 0;
            int count = getChildCount();
            for (int i = 0; i < count; i++) {
                View child = getChildAt(i);
                if (child.getVisibility() == View.GONE) continue;
                int cw = child.getMeasuredWidth();
                int ch = child.getMeasuredHeight();
                if (curX > 0 && curX + hGapPx + cw > innerMaxW) {
                    curY += rowH + vGapPx;
                    curX = 0;
                    rowH = 0;
                }
                int left = padL + (curX > 0 ? curX + hGapPx : 0);
                int top = padT + curY;
                child.layout(left, top, left + cw, top + ch);
                curX = (left - padL) + cw;
                rowH = Math.max(rowH, ch);
            }
        }
    }

    private final Activity act;
    private final UiKit.Palette p;
    private final KeybindingLogic.Config currentConfig;
    private final KeybindingLogic.Action action;
    private final KeybindingLogic.RuntimeState recorderRt = new KeybindingLogic.RuntimeState();
    private final KeyBridgeLogic.ModWatermark modWatermark = new KeyBridgeLogic.ModWatermark();
    private final KeyBridgeLogic.ModWatermark.ModResolution modRes =
        new KeyBridgeLogic.ModWatermark.ModResolution();

    private final int amberBg;
    private final int amberFg;
    private final int amberStroke;

    private KeybindingLogic.KeyChord draftChord;
    private int heldMods = 0;
    private long modifierHeldAtMs = 0L;
    private boolean sawNonModDuringHold = false;
    private boolean pendingSystemHijackHint = false;
    private boolean showHijackHint = false;

    private LinearLayout captureBox;
    private TextView chordDisplayTv;
    private TextView captureHintTv;
    private TextView bannerTv;
    private final List<ChipBinding> presetChips = new ArrayList<>();
    private TextView defaultChip;
    private TextView disableChip;
    private LinearLayout saveBtn;
    private TextView saveBtnTv;
    private UiKit.StyledDialog styledDialog;
    private boolean dialogWindowFocused = false;
    private boolean dialogDismissed = false;

    private static final class ChipBinding {
        final TextView view;
        final KeybindingLogic.KeyChord chord;

        ChipBinding(TextView view, KeybindingLogic.KeyChord chord) {
            this.view = view;
            this.chord = chord;
        }
    }

    private KeyRecorderDialog(Activity act, UiKit.Palette p,
                              KeybindingLogic.Config currentConfig,
                              KeybindingLogic.Action action) {
        this.act = act;
        this.p = p;
        this.currentConfig = currentConfig != null ? currentConfig : KeybindingLogic.Config.DEFAULT;
        this.action = action;
        this.draftChord = this.currentConfig.chordFor(action);
        this.amberBg = p.dark ? 0xFF3B2A12 : 0xFFFEF3C7;
        this.amberFg = p.dark ? 0xFFFBBF24 : 0xFFB45309;
        this.amberStroke = p.dark ? 0xFFD97706 : 0xFFF59E0B;
    }

    static UiKit.StyledDialog show(Activity act, UiKit.Palette p,
                                   KeybindingLogic.Config currentConfig,
                                   KeybindingLogic.Action action,
                                   String actionTitle, String actionSubtitle,
                                   Consumer<KeybindingLogic.Config> onSaved) {
        if (act == null || act.isFinishing() || act.isDestroyed() || p == null || action == null) {
            return null;
        }
        KeyRecorderDialog dlg = new KeyRecorderDialog(act, p, currentConfig, action);
        return dlg.buildAndShow(actionTitle, actionSubtitle, onSaved);
    }

    private UiKit.StyledDialog buildAndShow(String actionTitle, String actionSubtitle,
                                            Consumer<KeybindingLogic.Config> onSaved) {
        LinearLayout focusRoot = new LinearLayout(act) {
            @Override
            public void onWindowFocusChanged(boolean hasWindowFocus) {
                super.onWindowFocusChanged(hasWindowFocus);
                handleWindowFocusChanged(hasWindowFocus);
            }
        };
        focusRoot.setOrientation(LinearLayout.VERTICAL);

        LinearLayout content = new LinearLayout(act);
        content.setOrientation(LinearLayout.VERTICAL);

        if (actionSubtitle != null && !actionSubtitle.isEmpty()) {
            TextView subTv = UiKit.text(act, actionSubtitle, 12.5f, p.textSecondary, UiKit.SANS);
            subTv.setLineSpacing(UiKit.dp(act, 2), 1f);
            subTv.setPadding(UiKit.dp(act, 2), 0, UiKit.dp(act, 2), UiKit.dp(act, 12));
            content.addView(subTv);
        }

        /* 1. Live Capture Surface */
        captureBox = new LinearLayout(act);
        captureBox.setOrientation(LinearLayout.VERTICAL);
        captureBox.setGravity(Gravity.CENTER);
        captureBox.setMinimumHeight(UiKit.dp(act, 88));
        captureBox.setPadding(UiKit.dp(act, 16), UiKit.dp(act, 16), UiKit.dp(act, 16), UiKit.dp(act, 14));
        captureBox.setFocusable(true);
        captureBox.setFocusableInTouchMode(true);

        chordDisplayTv = UiKit.text(act, "", 20f, p.textPrimary, MONO_BOLD);
        chordDisplayTv.setGravity(Gravity.CENTER);
        captureBox.addView(chordDisplayTv, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        captureHintTv = UiKit.text(act, I18n.t(S.setsec_kbd_rec_hint_idle), 11.5f, p.textTertiary, UiKit.SANS);
        captureHintTv.setGravity(Gravity.CENTER);
        captureHintTv.setPadding(0, UiKit.dp(act, 6), 0, 0);
        captureBox.addView(captureHintTv, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        content.addView(captureBox, UiKit.lpMatchWrap(act, 0, 0));

        /* 2. Inline Validation / OEM Hijack Banner */
        bannerTv = UiKit.bannerBox(act, "", amberBg, amberFg);
        bannerTv.setLineSpacing(UiKit.dp(act, 2), 1f);
        bannerTv.setVisibility(View.GONE);
        content.addView(bannerTv, UiKit.lpMatchWrap(act, 10, 0));

        /* 3. Recommended Safe Presets */
        TextView presetHdr = UiKit.text(act, I18n.t(S.setsec_kbd_rec_presets_label),
            12f, p.textSecondary, UiKit.SANS_MED);
        presetHdr.setPadding(UiKit.dp(act, 2), UiKit.dp(act, 14), UiKit.dp(act, 2), UiKit.dp(act, 8));
        content.addView(presetHdr);

        FlowChipLayout presetFlow = new FlowChipLayout(act, 8, 8);
        for (KeybindingLogic.KeyChord preset : action.presets()) {
            TextView chip = buildChip(preset.format(), true, () -> selectDraftChord(preset));
            presetChips.add(new ChipBinding(chip, preset));
            presetFlow.addView(chip);
        }
        content.addView(presetFlow, UiKit.lpMatchWrap(act, 0, 0));

        /* 4. Utility Chips: Default & Disable */
        FlowChipLayout utilFlow = new FlowChipLayout(act, 8, 8);
        if (!action.defaultChord.isDisabled()) {
            defaultChip = buildChip(I18n.t(S.setsec_kbd_btn_default) + " (" + action.defaultChord.format() + ")",
                false, () -> selectDraftChord(action.defaultChord));
            utilFlow.addView(defaultChip);
            disableChip = buildChip(I18n.t(S.setsec_kbd_btn_disable),
                false, () -> selectDraftChord(KeybindingLogic.KeyChord.DISABLED));
        } else {
            defaultChip = null;
            disableChip = buildChip(
                I18n.t(S.setsec_kbd_btn_disable) + " (" + I18n.t(S.setsec_kbd_btn_default) + ")",
                false, () -> selectDraftChord(KeybindingLogic.KeyChord.DISABLED));
        }
        utilFlow.addView(disableChip);
        content.addView(utilFlow, UiKit.lpMatchWrap(act, 10, 2));

        ScrollView scroll = new ScrollView(act) {
            private final Rect vis = new Rect();

            @Override
            protected void onMeasure(int wSpec, int hSpec) {
                getWindowVisibleDisplayFrame(vis);
                int baseH = vis.height() > 0 ? vis.height() : act.getResources().getDisplayMetrics().heightPixels;
                int chromeReserve = UiKit.dp(act, 168);
                int maxH = Math.min(Math.round(baseH * 0.62f), Math.max(UiKit.dp(act, 100), baseH - chromeReserve));
                int mode = MeasureSpec.getMode(hSpec);
                int size = MeasureSpec.getSize(hSpec);
                int cap = (mode == MeasureSpec.UNSPECIFIED) ? maxH : Math.min(size, maxH);
                super.onMeasure(wSpec, MeasureSpec.makeMeasureSpec(Math.max(UiKit.dp(act, 100), cap), MeasureSpec.AT_MOST));
            }
        };
        scroll.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
        scroll.addView(content, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        focusRoot.addView(scroll, UiKit.lpMatchWrap(act, 0, 0));

        UiKit.StyledDialog sd = UiKit.styledDialog(act, p, actionTitle, focusRoot);
        sd.addSecondaryAction(p, I18n.t(S.common_cancel), sd::dismiss);
        saveBtn = sd.addPrimaryAction(p, I18n.t(S.common_save), () -> {
            KeybindingLogic.ValidationResult vr =
                KeybindingLogic.validateHostBinding(currentConfig, action, draftChord);
            if (vr.isError()) return;
            KeybindingLogic.Config nextCfg = vr.isConflict()
                ? currentConfig.withActionReplacingConflict(action, draftChord)
                : currentConfig.withAction(action, draftChord);
            sd.dismiss();
            if (onSaved != null) onSaved.accept(nextCfg);
        });
        saveBtnTv = findFirstTextView(saveBtn);

        styledDialog = sd;
        sd.dialog.setOnKeyListener((dlg, keyCode, ev) -> handleDialogKey(keyCode, ev));
        sd.dialog.setOnDismissListener(dlg -> {
            dialogDismissed = true;
            dialogWindowFocused = false;
            KeyBridgeClient.getInstance().detachHost(this);
        });
        refreshUi();
        sd.show();
        captureBox.requestFocus();
        return sd;
    }

    @Override
    public int getKeyBridgeRole() {
        return KeyBridgeLogic.HOST_ROLE_RECORDER;
    }

    @Override
    public int getKeyBridgeHostFlags() {
        int flags = 0;
        if (!dialogDismissed && dialogWindowFocused && !act.isFinishing() && !act.isDestroyed()) {
            flags |= KeyBridgeLogic.HOST_FLAG_ACTIVE;
        }
        if (act.isInMultiWindowMode()) {
            flags |= KeyBridgeLogic.HOST_FLAG_MULTI_WINDOW;
        }
        return flags;
    }

    @Override
    public View getKeyBridgeAnchorView() {
        if (styledDialog != null && styledDialog.dialog.getWindow() != null) {
            return styledDialog.dialog.getWindow().getDecorView();
        }
        return captureBox;
    }

    @Override
    public boolean onBridgedKeyEvent(KeyEvent ev, boolean syntheticRelease) {
        if (ev == null) return false;
        if (syntheticRelease) {
            clearHeldModifiers();
            refreshUi();
            return true;
        }
        return handleDialogKey(ev.getKeyCode(), ev);
    }

    @Override
    public void onKeyBridgeDisconnected() {
        clearHeldModifiers();
        refreshUi();
    }

    private void selectDraftChord(KeybindingLogic.KeyChord chord) {
        draftChord = chord != null ? chord : KeybindingLogic.KeyChord.DISABLED;
        showHijackHint = false;
        pendingSystemHijackHint = false;
        clearHeldModifiers();
        refreshUi();
    }

    private void clearHeldModifiers() {
        heldMods = 0;
        modifierHeldAtMs = 0L;
        sawNonModDuringHold = false;
        recorderRt.reset();
        modWatermark.reset();
    }

    private void handleWindowFocusChanged(boolean hasWindowFocus) {
        dialogWindowFocused = hasWindowFocus && !dialogDismissed;
        if (!hasWindowFocus) {
            KeyBridgeClient.getInstance().detachHost(this);
            if (modifierHeldAtMs > 0L && !sawNonModDuringHold) {
                pendingSystemHijackHint = true;
            }
            clearHeldModifiers();
            refreshUi();
        } else {
            KeyBridgeClient.getInstance().attachHost(act, this);
            if (pendingSystemHijackHint) {
                pendingSystemHijackHint = false;
                showHijackHint = true;
                refreshUi();
            }
        }
    }

    private boolean handleDialogKey(int keyCode, KeyEvent ev) {
        if (ev == null) return false;
        if (ev.getDeviceId() == KeyCharacterMap.VIRTUAL_KEYBOARD) return false;
        int src = ev.getSource();
        if ((src & InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD
                || (src & InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK) {
            return false;
        }
        if (isIgnoredSystemKey(keyCode)) return false;
        if (keyCode == KeyEvent.KEYCODE_BACK
                && !ev.isCtrlPressed() && !ev.isAltPressed() && !ev.isMetaPressed()) {
            return false;
        }

        int evAction = ev.getAction();
        if (evAction != KeyEvent.ACTION_DOWN && evAction != KeyEvent.ACTION_UP) return false;

        int rawEvdev = WaylandKeyboardController.resolveRawEvdev(ev);
        if (rawEvdev <= 0) return false;

        if ((ev.getFlags() & KeyEvent.FLAG_CANCELED) != 0) {
            if (modifierHeldAtMs > 0L && !sawNonModDuringHold) {
                showHijackHint = true;
            }
            clearHeldModifiers();
            refreshUi();
            return true;
        }

        boolean isDown = evAction == KeyEvent.ACTION_DOWN;
        long evTime = ev.getEventTime() > 0L ? ev.getEventTime() : SystemClock.uptimeMillis();
        int rawSideMods = WaylandKeyboardController.extractRawSideMods(ev);
        int rawLockMods = WaylandKeyboardController.extractRawLockMods(ev, ev.getScanCode(), keyCode);
        modWatermark.resolve(evTime, rawEvdev, isDown, rawSideMods, rawLockMods, false, modRes);
        KeybindingLogic.EvalResult res = recorderRt.evaluateRemapOnly(
            currentConfig, rawEvdev, isDown, ev.getRepeatCount(),
            modRes.evalRawSideMods, modRes.evalRawLockMods);

        if (res.kind != KeybindingLogic.EvalResult.Kind.FORWARD) {
            return true;
        }

        int effEvdev = res.evdev;
        if (effEvdev == KeybindingLogic.EVDEV_CAPS_LOCK || effEvdev == KeybindingLogic.EVDEV_NUM_LOCK) {
            return true;
        }
        int effDep = res.depressedMods & KeybindingLogic.MOD_MASK;

        if (isChordModifierEvdev(effEvdev)) {
            if (isDown) {
                int prevHeld = heldMods;
                heldMods = effDep;
                boolean addedNewMod = (effDep & ~prevHeld) != 0;
                if (addedNewMod) {
                    sawNonModDuringHold = false;
                }
                if ((effDep & (KeybindingLogic.MOD_CTRL | KeybindingLogic.MOD_ALT | KeybindingLogic.MOD_SUPER)) != 0
                        && (modifierHeldAtMs == 0L || addedNewMod)) {
                    modifierHeldAtMs = SystemClock.uptimeMillis();
                }
            } else {
                boolean releasedAltOrSuper = effEvdev == KeybindingLogic.EVDEV_ALT_L
                    || effEvdev == KeybindingLogic.EVDEV_ALT_R
                    || effEvdev == KeybindingLogic.EVDEV_META_L
                    || effEvdev == KeybindingLogic.EVDEV_META_R;
                if (releasedAltOrSuper && modifierHeldAtMs > 0L && !sawNonModDuringHold
                        && (SystemClock.uptimeMillis() - modifierHeldAtMs) >= HIJACK_MOD_HOLD_MIN_MS) {
                    showHijackHint = true;
                }
                heldMods = effDep;
                if ((effDep & (KeybindingLogic.MOD_CTRL | KeybindingLogic.MOD_ALT | KeybindingLogic.MOD_SUPER)) == 0) {
                    modifierHeldAtMs = 0L;
                }
                if (effDep == 0) {
                    sawNonModDuringHold = false;
                }
            }
            refreshUi();
            return true;
        }

        if (isDown) {
            sawNonModDuringHold = true;
            showHijackHint = false;
            pendingSystemHijackHint = false;
            draftChord = KeybindingLogic.KeyChord.of(effDep, effEvdev);
            heldMods = effDep;
            refreshUi();
            return true;
        }

        heldMods = effDep;
        refreshUi();
        return true;
    }

    private void refreshUi() {
        KeybindingLogic.ValidationResult vr =
            KeybindingLogic.validateHostBinding(currentConfig, action, draftChord);
        boolean showingHeldPreview = heldMods != 0 && !sawNonModDuringHold;

        if (showingHeldPreview) {
            chordDisplayTv.setText(formatHeldMods(heldMods));
            chordDisplayTv.setTextColor(p.accentText);
            captureHintTv.setText(I18n.t(S.setsec_kbd_rec_hint_holding));
            captureBox.setBackground(UiKit.roundRectStroke(act, p.bg, p.accent, 1.5f, 14f));
        } else {
            if (draftChord.isDisabled()) {
                chordDisplayTv.setText(I18n.t(S.common_disabled));
                chordDisplayTv.setTextColor(p.textSecondary);
            } else {
                chordDisplayTv.setText(draftChord.format());
                chordDisplayTv.setTextColor(p.textPrimary);
            }
            captureHintTv.setText(I18n.t(S.setsec_kbd_rec_hint_idle));
            int borderColor;
            float borderDp;
            if (vr.isError()) {
                borderColor = p.danger;
                borderDp = 1.5f;
            } else if (vr.isConflict() || showHijackHint || vr.isWarning()) {
                borderColor = amberStroke;
                borderDp = 1.2f;
            } else {
                borderColor = p.stroke;
                borderDp = 1f;
            }
            captureBox.setBackground(UiKit.roundRectStroke(act, p.bg, borderColor, borderDp, 14f));
        }

        /* Validation / OEM hijack banner */
        String bannerText = null;
        int bannerBg = amberBg;
        int bannerFg = amberFg;
        if (vr.isError()) {
            bannerBg = p.dangerSoft;
            bannerFg = p.danger;
            bannerText = errorMessageFor(vr.reason);
        } else if (vr.isConflict()) {
            String otherName = SettingsInputSection.actionTitle(vr.conflictingAction);
            bannerText = (vr.reason == KeybindingLogic.Reason.CONFLICTS_SHIFT_REVERSE)
                ? I18n.t(S.setsec_kbd_warn_conflict_shift, otherName)
                : I18n.t(S.setsec_kbd_warn_conflict, otherName);
        } else if (showHijackHint) {
            bannerText = I18n.t(S.setsec_kbd_warn_oem_hijack);
        } else if (vr.isWarning()) {
            bannerText = warningMessageFor(vr.reason);
        }

        if (bannerText != null && !bannerText.isEmpty()) {
            bannerTv.setText(bannerText);
            bannerTv.setTextColor(bannerFg);
            bannerTv.setBackground(UiKit.roundRect(act, bannerBg, 12f));
            bannerTv.setVisibility(View.VISIBLE);
        } else {
            bannerTv.setVisibility(View.GONE);
        }

        /* Preset & utility chip highlight state */
        for (ChipBinding cb : presetChips) {
            styleChip(cb.view, cb.chord.equals(draftChord), true);
        }
        styleChip(defaultChip, action.defaultChord.equals(draftChord), false);
        styleChip(disableChip, draftChord.isDisabled(), false);

        /* Save button enabled / label state */
        if (saveBtn != null) {
            boolean canSave = !vr.isError();
            saveBtn.setEnabled(canSave);
            saveBtn.setAlpha(canSave ? 1f : 0.45f);
            if (saveBtnTv != null) {
                saveBtnTv.setText(vr.isConflict()
                    ? I18n.t(S.setsec_kbd_btn_replace_save)
                    : I18n.t(S.common_save));
            }
        }
    }

    private TextView buildChip(String label, boolean monospace, Runnable onClick) {
        TextView tv = UiKit.text(act, label, 12.5f, p.textPrimary, monospace ? Typeface.MONOSPACE : UiKit.SANS_MED);
        tv.setGravity(Gravity.CENTER);
        tv.setMinimumHeight(UiKit.dp(act, 32));
        tv.setPadding(UiKit.dp(act, 12), UiKit.dp(act, 6), UiKit.dp(act, 12), UiKit.dp(act, 6));
        tv.setClickable(true);
        tv.setFocusable(false);
        tv.setOnClickListener(v -> {
            if (onClick != null) onClick.run();
        });
        return tv;
    }

    private void styleChip(TextView tv, boolean selected, boolean monospace) {
        if (tv == null) return;
        int fill = selected ? p.accentSoft : p.surfaceMuted;
        int fg = selected ? p.accentText : p.textPrimary;
        int ripple = selected ? p.accentPressed : p.surfacePressed;
        GradientDrawable content = selected
            ? UiKit.roundRectStroke(act, fill, p.accent, 1f, 999f)
            : UiKit.roundRect(act, fill, 999f);
        GradientDrawable mask = UiKit.roundRect(act, 0xFFFFFFFF, 999f);
        Drawable bg = new RippleDrawable(ColorStateList.valueOf(ripple), content, mask);
        tv.setBackground(bg);
        tv.setTextColor(fg);
        tv.setTypeface(monospace ? (selected ? MONO_BOLD : Typeface.MONOSPACE) : (selected ? UiKit.SANS_BOLD : UiKit.SANS_MED));
    }

    private static String errorMessageFor(KeybindingLogic.Reason reason) {
        if (reason == KeybindingLogic.Reason.INVALID_KEY) {
            return I18n.t(S.setsec_kbd_err_invalid_key);
        }
        if (reason == KeybindingLogic.Reason.MODIFIER_ONLY) {
            return I18n.t(S.setsec_kbd_err_mod_only);
        }
        return I18n.t(S.setsec_kbd_err_needs_mod);
    }

    private static String warningMessageFor(KeybindingLogic.Reason reason) {
        if (reason == KeybindingLogic.Reason.UNLOCK_DISABLE_CAUTION) {
            return I18n.t(S.setsec_kbd_warn_unlock_disable);
        }
        return I18n.t(S.setsec_kbd_warn_common_linux);
    }

    private static String formatHeldMods(int mods) {
        StringBuilder sb = new StringBuilder();
        if ((mods & KeybindingLogic.MOD_CTRL) != 0) sb.append("Ctrl + ");
        if ((mods & KeybindingLogic.MOD_ALT) != 0) sb.append("Alt + ");
        if ((mods & KeybindingLogic.MOD_SHIFT) != 0) sb.append("Shift + ");
        if ((mods & KeybindingLogic.MOD_SUPER) != 0) sb.append("Super + ");
        sb.append("...");
        return sb.toString();
    }

    private static boolean isChordModifierEvdev(int evdev) {
        return evdev == KeybindingLogic.EVDEV_CTRL_L
            || evdev == KeybindingLogic.EVDEV_CTRL_R
            || evdev == KeybindingLogic.EVDEV_SHIFT_L
            || evdev == KeybindingLogic.EVDEV_SHIFT_R
            || evdev == KeybindingLogic.EVDEV_ALT_L
            || evdev == KeybindingLogic.EVDEV_ALT_R
            || evdev == KeybindingLogic.EVDEV_META_L
            || evdev == KeybindingLogic.EVDEV_META_R;
    }

    private static boolean isIgnoredSystemKey(int kc) {
        return kc == KeyEvent.KEYCODE_VOLUME_UP
            || kc == KeyEvent.KEYCODE_VOLUME_DOWN
            || kc == KeyEvent.KEYCODE_VOLUME_MUTE
            || kc == KeyEvent.KEYCODE_POWER
            || kc == KeyEvent.KEYCODE_HOME
            || kc == KeyEvent.KEYCODE_APP_SWITCH;
    }

    private static TextView findFirstTextView(ViewGroup parent) {
        if (parent == null) return null;
        for (int i = 0; i < parent.getChildCount(); i++) {
            View child = parent.getChildAt(i);
            if (child instanceof TextView) return (TextView) child;
        }
        return null;
    }
}
