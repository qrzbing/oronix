package today.honkai.oronix.ui;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.hardware.input.InputManager;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import today.honkai.oronix.GamepadServer;
import today.honkai.oronix.I18n;
import today.honkai.oronix.R;
import today.honkai.oronix.S;
import today.honkai.oronix.WaylandServer;
import today.honkai.oronix.core.ComponentHubLogic;
import today.honkai.oronix.core.PrefsStore;
import today.honkai.oronix.core.SystemSettingsIntents;
import today.honkai.oronix.core.UpdateManifestLogic;
import today.honkai.oronix.display.ViewportLayoutLogic;
import today.honkai.oronix.input.ImePolicyLogic;
import today.honkai.oronix.input.KeyBridgeClient;
import today.honkai.oronix.input.KeyBridgeLogic;
import today.honkai.oronix.input.KeybindingLogic;
import today.honkai.oronix.platform.UpdateHubStore;

/**
 * Input-related settings sections: IME Mode, Back Button Mode, Input Controls, and Gamepad.
 */
final class SettingsInputSection implements SettingsSectionActivity.SectionController {
    private static final float[] TRACKPAD_SENS_VALS = { 0.5f, 0.8f, 1.0f, 1.5f, 2.5f };
    private static final String[] TRACKPAD_SENS_LABELS = { "0.5x", "0.8x", "1.0x", "1.5x", "2.5x" };

    private final SettingsSectionActivity.Host host;

    private boolean gamepadListenerRegistered;
    private boolean keyBridgeListenerRegistered;
    private boolean hubListenerRegistered;
    private KeyBridgeClient.CompanionState lastKbState;
    private int lastKbRequestedScope = -1;
    private int lastKbEffectiveScope = -1;
    private final InputManager.InputDeviceListener gamepadInputListener = new InputManager.InputDeviceListener() {
        @Override public void onInputDeviceAdded(int deviceId) { refreshGamepadSection(); }
        @Override public void onInputDeviceRemoved(int deviceId) { refreshGamepadSection(); }
        @Override public void onInputDeviceChanged(int deviceId) { refreshGamepadSection(); }
    };
    private final Runnable gamepadServerListener = this::refreshGamepadSection;
    private final Runnable keyBridgeStatusListener = this::refreshKeyBridgeSection;
    private final Runnable hubListener = this::onHubUpdated;

    SettingsInputSection(SettingsSectionActivity.Host host) {
        this.host = host;
    }

    private void onHubUpdated() {
        if (host.isAlive()) host.render();
    }

    @Override
    public void onResume(String section) {
        if (SettingsSectionActivity.SECTION_GAMEPAD.equals(section)) {
            registerGamepadListeners();
            host.render();
        } else if (SettingsSectionActivity.SECTION_KEYBINDINGS.equals(section)) {
            registerKeyBridgeListener();
            if (!hubListenerRegistered) {
                hubListenerRegistered = true;
                UpdateHubStore.addListener(hubListener);
            }
            UpdateHubStore.refreshSnapshotAsync(host.activity());
            KeyBridgeClient.getInstance().refreshStatus(host.activity());
            refreshKeyBridgeSection();
        }
    }

    @Override
    public void onPause(String section) {
        unregisterGamepadListeners();
        unregisterKeyBridgeListener();
        unregisterHubListener();
    }

    @Override
    public void onDestroy(String section) {
        unregisterGamepadListeners();
        unregisterKeyBridgeListener();
        unregisterHubListener();
    }

    private void unregisterHubListener() {
        if (!hubListenerRegistered) return;
        hubListenerRegistered = false;
        UpdateHubStore.removeListener(hubListener);
    }

    private void registerKeyBridgeListener() {
        if (keyBridgeListenerRegistered) return;
        keyBridgeListenerRegistered = true;
        KeyBridgeClient.getInstance().addStatusListener(host.activity(), keyBridgeStatusListener);
    }

    private void unregisterKeyBridgeListener() {
        if (!keyBridgeListenerRegistered) return;
        keyBridgeListenerRegistered = false;
        KeyBridgeClient.getInstance().removeStatusListener(keyBridgeStatusListener);
    }

    private void refreshKeyBridgeSection() {
        if (!host.isAlive()) return;
        KeyBridgeClient.StatusSnapshot snap =
            KeyBridgeClient.getInstance().getStatusSnapshot(host.activity());
        if (snap.state == lastKbState
                && snap.requestedScope == lastKbRequestedScope
                && snap.effectiveScope == lastKbEffectiveScope) {
            return;
        }
        host.render();
    }

    private void registerGamepadListeners() {
        GamepadServer.addDeviceListener(gamepadServerListener);
        if (gamepadListenerRegistered) return;
        InputManager im = (InputManager) host.activity().getSystemService(Context.INPUT_SERVICE);
        if (im != null) {
            try {
                im.registerInputDeviceListener(gamepadInputListener, host.uiHandler());
                gamepadListenerRegistered = true;
            } catch (Throwable ignored) {}
        }
    }

    private void unregisterGamepadListeners() {
        GamepadServer.removeDeviceListener(gamepadServerListener);
        if (!gamepadListenerRegistered) return;
        gamepadListenerRegistered = false;
        InputManager im = (InputManager) host.activity().getSystemService(Context.INPUT_SERVICE);
        if (im != null) {
            try {
                im.unregisterInputDeviceListener(gamepadInputListener);
            } catch (Throwable ignored) {}
        }
    }

    private void refreshGamepadSection() {
        if (host.isAlive()) host.render();
    }

    @Override
    public void render(String section, FormBuilder form) {
        switch (section) {
            case SettingsSectionActivity.SECTION_IME_MODE:
                renderImeMode(form);
                break;
            case SettingsSectionActivity.SECTION_BACK_MODE:
                renderBackMode(form);
                break;
            case SettingsSectionActivity.SECTION_INPUT_CONTROLS:
                renderInputControls(form);
                break;
            case SettingsSectionActivity.SECTION_KEYBINDINGS:
                renderKeybindings(form);
                break;
            case SettingsSectionActivity.SECTION_GAMEPAD:
                renderGamepad(form);
                break;
            default:
                break;
        }
    }

    /* ======================== IME MODE ======================== */

    private void renderImeMode(FormBuilder form) {
        Activity act = host.activity();
        UiKit.Palette p = host.palette();
        host.page().setTitle(I18n.t(S.main_set_ime_mode));
        host.page().setSubtitle(I18n.t(S.setsec_ime_sub));

        /* 1. Viewport layout avoidance */
        List<FormBuilder.RadioOption> layoutOpts = Arrays.asList(
            FormBuilder.RadioOption.of(ImePolicyLogic.IME_MODE_RESIZE,
                I18n.t(S.setsec_ime_resize_title), I18n.t(S.setsec_ime_resize_sub)),
            FormBuilder.RadioOption.of(ImePolicyLogic.IME_MODE_OVERLAY,
                I18n.t(S.distro_ime_overlay), I18n.t(S.setsec_ime_overlay_sub)),
            FormBuilder.RadioOption.of(ImePolicyLogic.IME_MODE_PAN,
                I18n.t(S.distro_ime_pan), I18n.t(S.setsec_ime_pan_sub))
        );
        form.radioSection(I18n.t(S.setsec_ime_sec_layout), layoutOpts, PrefsStore.getImeMode(act), key -> {
            PrefsStore.setImeMode(act, key);
            WaylandServer.refreshDisplaySettings();
            host.render();
        });

        /* 2. Physical keyboard input mode */
        String localHwKbdMode = PrefsStore.getLocalHwKbdMode(act);
        List<FormBuilder.RadioOption> hwKbdOpts = Arrays.asList(
            FormBuilder.RadioOption.of(PrefsStore.EXT_HW_KBD_ANDROID_IME,
                I18n.t(S.setsec_ime_hw_kbd_android_title), I18n.t(S.setsec_ime_hw_kbd_android_sub)),
            FormBuilder.RadioOption.of(PrefsStore.EXT_HW_KBD_DIRECT,
                I18n.t(S.setsec_ime_hw_kbd_direct_title), I18n.t(S.setsec_ime_hw_kbd_direct_sub))
        );
        form.radioSection(I18n.t(S.setsec_ime_sec_hw_kbd), hwKbdOpts, localHwKbdMode, key -> {
            PrefsStore.setLocalHwKbdMode(act, key);
            WaylandServer.refreshDisplaySettings();
            host.render();
        });

        /* 3. Touch auto-show threshold: weakest evidence that suffices to show the soft keyboard */
        List<FormBuilder.RadioOption> autoShowOpts = Arrays.asList(
            FormBuilder.RadioOption.of(ImePolicyLogic.AUTO_SHOW_FOCUS,
                I18n.t(S.setsec_ime_auto_show_focus_title), I18n.t(S.setsec_ime_auto_show_focus_sub)),
            FormBuilder.RadioOption.of(ImePolicyLogic.AUTO_SHOW_TAP,
                I18n.t(S.setsec_ime_auto_show_tap_title), I18n.t(S.setsec_ime_auto_show_tap_sub)),
            FormBuilder.RadioOption.of(ImePolicyLogic.AUTO_SHOW_MANUAL,
                I18n.t(S.setsec_ime_auto_show_manual_title), I18n.t(S.setsec_ime_auto_show_manual_sub))
        );
        form.radioSection(I18n.t(S.setsec_ime_sec_auto_popup), autoShowOpts, PrefsStore.getImeAutoShow(act), key -> {
            PrefsStore.setImeAutoShow(act, key);
            WaylandServer.refreshDisplaySettings();
            host.render();
        });

        /* 4. Floating IME button (orthogonal to direct / android_ime; customizable tap & long-press) */
        String curBtnMode = PrefsStore.getImeFloatingBtnMode(act);
        String curTapAct = PrefsStore.getImeFloatingBtnTapAction(act);
        String curLongAct = PrefsStore.getImeFloatingBtnLongPressAction(act);
        String[] btnModeKeys = {
            ImePolicyLogic.FLOATING_BTN_AUTO,
            ImePolicyLogic.FLOATING_BTN_ALWAYS,
            ImePolicyLogic.FLOATING_BTN_NEVER
        };
        String[] btnModeLabels = {
            I18n.t(S.setsec_ime_btn_auto_opt),
            I18n.t(S.setsec_ime_btn_always_short),
            I18n.t(S.setsec_ime_btn_never_short)
        };
        String[] tapActKeys = {
            ImePolicyLogic.ACTION_TOGGLE_SOFT_UI,
            ImePolicyLogic.ACTION_TOGGLE_BRIDGE,
            ImePolicyLogic.ACTION_IME_PICKER,
            ImePolicyLogic.ACTION_MENU,
            ImePolicyLogic.ACTION_NONE
        };
        String[] tapActLabels = {
            I18n.t(S.setsec_ime_act_soft_def),
            I18n.t(S.setsec_ime_act_bridge_short),
            I18n.t(S.setsec_ime_act_picker_short),
            I18n.t(S.setsec_ime_act_menu_short),
            I18n.t(S.common_none)
        };
        String[] longActKeys = {
            ImePolicyLogic.ACTION_MENU,
            ImePolicyLogic.ACTION_IME_PICKER,
            ImePolicyLogic.ACTION_TOGGLE_BRIDGE,
            ImePolicyLogic.ACTION_TOGGLE_SOFT_UI,
            ImePolicyLogic.ACTION_NONE
        };
        String[] longActLabels = {
            I18n.t(S.setsec_ime_act_menu_def),
            I18n.t(S.setsec_ime_act_picker_short),
            I18n.t(S.setsec_ime_act_bridge_short),
            I18n.t(S.setsec_ime_act_soft_short),
            I18n.t(S.common_none)
        };
        form.section(I18n.t(S.setsec_ime_sec_floating_btn), card -> {
            card.nav(
                I18n.t(S.setsec_ime_btn_mode_title), I18n.t(S.setsec_ime_btn_mode_sub),
                PrefsStore.imeFloatingBtnModeLabel(curBtnMode), () -> {
                    int idx = indexOfKey(btnModeKeys, curBtnMode);
                    SelectionDialog.showSingleChoice(act, p, I18n.t(S.setsec_ime_btn_mode_title),
                        btnModeLabels, idx, chosen -> {
                            PrefsStore.setImeFloatingBtnMode(act, btnModeKeys[chosen]);
                            WaylandServer.refreshDisplaySettings();
                            host.render();
                        });
                });
            if (!ImePolicyLogic.FLOATING_BTN_NEVER.equals(curBtnMode)) {
                card.nav(
                    I18n.t(S.setsec_ime_btn_tap_title), I18n.t(S.setsec_ime_btn_tap_sub),
                    PrefsStore.imeFloatingBtnActionLabel(curTapAct), () -> {
                        int idx = indexOfKey(tapActKeys, curTapAct);
                        SelectionDialog.showSingleChoice(act, p, I18n.t(S.setsec_ime_btn_tap_title),
                            tapActLabels, idx, chosen -> {
                                PrefsStore.setImeFloatingBtnTapAction(act, tapActKeys[chosen]);
                                WaylandServer.refreshDisplaySettings();
                                host.render();
                            });
                    });
                card.nav(
                    I18n.t(S.setsec_ime_btn_long_title), I18n.t(S.setsec_ime_btn_long_sub),
                    PrefsStore.imeFloatingBtnActionLabel(curLongAct), () -> {
                        int idx = indexOfKey(longActKeys, curLongAct);
                        SelectionDialog.showSingleChoice(act, p, I18n.t(S.setsec_ime_btn_long_title),
                            longActLabels, idx, chosen -> {
                                PrefsStore.setImeFloatingBtnLongPressAction(act, longActKeys[chosen]);
                                WaylandServer.refreshDisplaySettings();
                                host.render();
                            });
                    });
            }
        });

        /* 5. Toggle Android IME shortcut (live status & direct key recorder) */
        KeybindingLogic.Config kbCfg = PrefsStore.getKeybindings(act);
        KeybindingLogic.Action toggleAct = KeybindingLogic.Action.TOGGLE_IME;
        KeybindingLogic.KeyChord toggleChord = kbCfg.chordFor(toggleAct);
        String toggleVal = toggleChord.isDisabled() ? I18n.t(S.common_disabled) : toggleChord.format();
        String toggleTitle = actionTitle(toggleAct);
        String toggleSub = actionSubtitle(toggleAct);
        form.section(I18n.t(S.setsec_ime_sec_shortcut), card -> card.nav(
            toggleTitle, toggleSub, toggleVal,
            () -> KeyRecorderDialog.show(act, p, kbCfg, toggleAct, toggleTitle, toggleSub, this::saveKeybindings)));

        /* 6. Manual bridge override recovery policy (latch vs auto_reset) */
        List<FormBuilder.RadioOption> dismissOpts = Arrays.asList(
            FormBuilder.RadioOption.of(ImePolicyLogic.IME_DISMISS_LATCH,
                I18n.t(S.setsec_ime_dismiss_latch_title), I18n.t(S.setsec_ime_dismiss_latch_sub)),
            FormBuilder.RadioOption.of(ImePolicyLogic.IME_DISMISS_AUTO_RESET,
                I18n.t(S.setsec_ime_dismiss_reset_title), I18n.t(S.setsec_ime_dismiss_reset_sub))
        );
        form.radioSection(I18n.t(S.setsec_ime_sec_dismiss), dismissOpts,
            PrefsStore.getImeDismissPolicy(act), key -> {
                PrefsStore.setImeDismissPolicy(act, key);
                WaylandServer.refreshDisplaySettings();
                host.render();
            });

        /* 7. Feedback (optional IME switch toast) */
        form.section(I18n.t(S.setsec_ime_sec_feedback), card -> card.toggle(
            I18n.t(S.setsec_ime_switch_toast_title), I18n.t(S.setsec_ime_switch_toast_sub),
            PrefsStore.isImeSwitchToastEnabled(act), on -> {
                PrefsStore.setImeSwitchToastEnabled(act, on);
                host.render();
            }));

        /* 8. Compatibility workarounds for buggy third-party IMEs (all opt-in, default off) */
        form.section(I18n.t(S.setsec_ime_sec_compat), card -> {
            if (PrefsStore.EXT_HW_KBD_ANDROID_IME.equals(localHwKbdMode)) {
                card.toggle(
                    I18n.t(S.setsec_ime_hw_auto_show_title), I18n.t(S.setsec_ime_hw_auto_show_sub),
                    PrefsStore.isHwKbdAutoShowImeEnabled(act), on -> {
                        PrefsStore.setHwKbdAutoShowImeEnabled(act, on);
                        WaylandServer.refreshDisplaySettings();
                        host.render();
                    });
            }
            card.toggle(
                I18n.t(S.setsec_ime_nav_bypass_title), I18n.t(S.setsec_ime_nav_bypass_sub),
                PrefsStore.isImeNavBypassHiddenEnabled(act), on -> {
                    PrefsStore.setImeNavBypassHiddenEnabled(act, on);
                    host.render();
                });
        });

        /* 9. Reset IME settings */
        form.section(I18n.t(S.setsec_kbd_sec_reset), card -> card
            .action(I18n.t(S.setsec_ime_reset_title), I18n.t(S.setsec_ime_reset_sub), true, () -> {
                if (PrefsStore.isImeSettingsDefault(act)) {
                    Toast.makeText(act, I18n.t(S.setsec_ime_already_default), Toast.LENGTH_SHORT).show();
                    return;
                }
                UiKit.styledConfirmDialog(act, p,
                    I18n.t(S.setsec_ime_reset_confirm_title),
                    I18n.t(S.setsec_ime_reset_confirm_msg),
                    I18n.t(S.common_reset), true, () -> {
                        PrefsStore.resetImeSettings(act);
                        WaylandServer.refreshDisplaySettings();
                        Toast.makeText(act, I18n.t(S.setsec_ime_reset_done), Toast.LENGTH_SHORT).show();
                        host.render();
                    });
            }));

        form.footer(I18n.t(S.setsec_ime_footer));
    }

    private static int indexOfKey(String[] keys, String val) {
        for (int i = 0; i < keys.length; i++) {
            if (keys[i].equals(val)) return i;
        }
        return 0;
    }

    /* ======================== BACK MODE ======================== */

    private void renderBackMode(FormBuilder form) {
        Activity act = host.activity();
        host.page().setTitle(I18n.t(S.main_set_back_mode));
        host.page().setSubtitle(I18n.t(S.setsec_back_sub));

        List<FormBuilder.RadioOption> opts = Arrays.asList(
            FormBuilder.RadioOption.of(ViewportLayoutLogic.BACK_MODE_ESC,
                I18n.t(S.setsec_back_esc_title), I18n.t(S.setsec_back_esc_sub)),
            FormBuilder.RadioOption.of(ViewportLayoutLogic.BACK_MODE_NAV_BACK,
                I18n.t(S.distro_back_nav_back), I18n.t(S.setsec_back_nav_sub)),
            FormBuilder.RadioOption.of(ViewportLayoutLogic.BACK_MODE_BACKGROUND,
                I18n.t(S.distro_back_background), I18n.t(S.setsec_back_bg_sub)),
            FormBuilder.RadioOption.of(ViewportLayoutLogic.BACK_MODE_DOUBLE_CLOSE,
                I18n.t(S.distro_back_double_close), I18n.t(S.setsec_back_dbl_sub)),
            FormBuilder.RadioOption.of(ViewportLayoutLogic.BACK_MODE_IGNORE,
                I18n.t(S.distro_back_ignore), I18n.t(S.setsec_back_ignore_sub))
        );
        form.radioCard(6, opts, PrefsStore.getBackMode(act), key -> {
            PrefsStore.setBackMode(act, key);
            host.render();
        }).footer(I18n.t(S.setsec_back_footer));
    }

    /* ======================== INPUT CONTROLS ======================== */

    private void renderInputControls(FormBuilder form) {
        Activity act = host.activity();
        host.page().setTitle(I18n.t(S.main_set_input_controls));
        host.page().setSubtitle(I18n.t(S.setsec_input_sub));

        boolean trackpadMode = PrefsStore.isTrackpadMode(act);
        float sens = PrefsStore.getTrackpadSensitivity(act);
        boolean naturalScroll = PrefsStore.isTrackpadNaturalScroll(act);
        boolean tapClick = PrefsStore.isTrackpadTapClick(act);
        boolean railEnabled = PrefsStore.isModRailEnabled(act);
        boolean dockRight = PrefsStore.isModRailRight(act);
        boolean mmb3Enabled = PrefsStore.isThreeFingerMmbEnabled(act);

        /* 1. Touch Input Mode */
        List<FormBuilder.RadioOption> modeOpts = Arrays.asList(
            FormBuilder.RadioOption.of(PrefsStore.TOUCH_MODE_DIRECT,
                I18n.t(S.setsec_input_mode_direct_title), I18n.t(S.setsec_input_mode_direct_sub)),
            FormBuilder.RadioOption.of(PrefsStore.TOUCH_MODE_TRACKPAD,
                I18n.t(S.setsec_input_mode_trackpad_title), I18n.t(S.setsec_input_mode_trackpad_sub))
        );
        form.radioSection(I18n.t(S.setsec_input_mode_sec), modeOpts,
            trackpadMode ? PrefsStore.TOUCH_MODE_TRACKPAD : PrefsStore.TOUCH_MODE_DIRECT, key -> {
                PrefsStore.setTouchMode(act, key);
                WaylandServer.refreshDisplaySettings();
                host.render();
            });

        /* 2. Trackpad Options */
        int sensSel = 2;
        float bestDiff = Float.MAX_VALUE;
        for (int i = 0; i < TRACKPAD_SENS_VALS.length; i++) {
            float d = Math.abs(sens - TRACKPAD_SENS_VALS[i]);
            if (d < bestDiff) {
                bestDiff = d;
                sensSel = i;
            }
        }
        final int initSensSel = sensSel;
        form.section(I18n.t(S.setsec_input_trackpad_sec), card -> card
            .segmented(I18n.t(S.setsec_input_tp_sens_title), TRACKPAD_SENS_LABELS, initSensSel, idx -> {
                PrefsStore.setTrackpadSensitivity(act, TRACKPAD_SENS_VALS[idx]);
                WaylandServer.refreshDisplaySettings();
                host.render();
            })
            .toggle(I18n.t(S.setsec_input_tp_natural_title), I18n.t(S.setsec_input_tp_natural_sub),
                naturalScroll, on -> {
                    PrefsStore.setTrackpadNaturalScroll(act, on);
                    WaylandServer.refreshDisplaySettings();
                })
            .toggle(I18n.t(S.setsec_input_tp_tap_title), I18n.t(S.setsec_input_tp_tap_sub),
                tapClick, on -> {
                    PrefsStore.setTrackpadTapClick(act, on);
                    WaylandServer.refreshDisplaySettings();
                }));

        /* 3. Floating Modifier & MMB Rail */
        form.section(I18n.t(S.setsec_input_rail_sec), card -> card
            .toggle(I18n.t(S.setsec_input_rail_title), I18n.t(S.setsec_input_rail_sub),
                railEnabled, on -> {
                    PrefsStore.setModRailEnabled(act, on);
                    WaylandServer.refreshDisplaySettings();
                    host.render();
                }));

        List<FormBuilder.RadioOption> edgeOpts = Arrays.asList(
            FormBuilder.RadioOption.of("left",
                I18n.t(S.setsec_input_rail_edge_left), I18n.t(S.setsec_input_rail_edge_left_sub)),
            FormBuilder.RadioOption.of("right",
                I18n.t(S.setsec_input_rail_edge_right), I18n.t(S.setsec_input_rail_edge_right_sub))
        );
        form.radioSection(I18n.t(S.setsec_input_rail_edge_sec), edgeOpts, dockRight ? "right" : "left", key -> {
            PrefsStore.setModRailRight(act, "right".equals(key));
            WaylandServer.refreshDisplaySettings();
            host.render();
        });

        /* 4. 3-Finger Drag Middle Click */
        form.section(I18n.t(S.setsec_input_gesture_sec), card -> card
            .toggle(I18n.t(S.setsec_input_three_finger_title), I18n.t(S.setsec_input_three_finger_sub),
                mmb3Enabled, on -> {
                    PrefsStore.setThreeFingerMmbEnabled(act, on);
                    WaylandServer.refreshDisplaySettings();
                }));

        form.footer(I18n.t(S.setsec_input_footer));
    }

    /* ======================== KEYBOARD SHORTCUTS & REMAPPING ======================== */

    static String actionTitle(KeybindingLogic.Action a) {
        if (a == null) return "";
        switch (a) {
            case UNLOCK_POINTER:   return I18n.t(S.setsec_kbd_act_unlock_title);
            case EXT_CYCLE_WINDOW: return I18n.t(S.setsec_kbd_act_cycle_title);
            case EXT_START_MENU:   return I18n.t(S.setsec_kbd_act_menu_title);
            case TOGGLE_IME:       return I18n.t(S.setsec_kbd_act_ime_title);
            default:               return a.id;
        }
    }

    private static String actionSubtitle(KeybindingLogic.Action a) {
        switch (a) {
            case UNLOCK_POINTER:   return I18n.t(S.setsec_kbd_act_unlock_sub);
            case EXT_CYCLE_WINDOW: return I18n.t(S.setsec_kbd_act_cycle_sub);
            case EXT_START_MENU:   return I18n.t(S.setsec_kbd_act_menu_sub);
            case TOGGLE_IME:       return I18n.t(S.setsec_kbd_act_ime_sub);
            default:               return "";
        }
    }

    private static String remapSlotTitle(KeybindingLogic.RemapSlot slot) {
        if (slot == KeybindingLogic.RemapSlot.GRAVE) {
            return I18n.t(S.setsec_kbd_remap_grave_title);
        }
        return KeybindingLogic.evdevLabel(slot.srcEvdev);
    }

    private static String remapSlotSubtitle(KeybindingLogic.RemapSlot slot) {
        switch (slot) {
            case CAPS_LOCK:  return I18n.t(S.setsec_kbd_remap_caps_sub);
            case RIGHT_ALT:  return I18n.t(S.setsec_kbd_remap_ralt_sub);
            case RIGHT_CTRL: return I18n.t(S.setsec_kbd_remap_rctrl_sub);
            case ESC:        return I18n.t(S.setsec_kbd_remap_esc_sub);
            case GRAVE:      return I18n.t(S.setsec_kbd_remap_grave_sub);
            default:         return "";
        }
    }

    private static String remapTargetLabel(KeybindingLogic.RemapSlot slot, int dstEvdev) {
        if (dstEvdev == slot.srcEvdev) {
            return I18n.t(S.setsec_kbd_remap_default_val, KeybindingLogic.evdevLabel(slot.srcEvdev));
        }
        if (dstEvdev == KeybindingLogic.EVDEV_DISABLED) {
            return I18n.t(S.common_disabled);
        }
        return KeybindingLogic.evdevLabel(dstEvdev);
    }

    private void saveKeybindings(KeybindingLogic.Config nextCfg) {
        Activity act = host.activity();
        PrefsStore.setKeybindings(act, nextCfg);
        KeyBridgeClient.getInstance().onConfigChanged(act);
        host.render();
    }

    private void openKeyBridgeCompanion(Activity act) {
        try {
            Intent intent = new Intent();
            intent.setComponent(new ComponentName(
                KeyBridgeLogic.COMPANION_PACKAGE, KeyBridgeLogic.COMPANION_SETUP_ACTIVITY_CLASS));
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            act.startActivity(intent);
        } catch (Throwable ignored) {
            Toast.makeText(act, I18n.t(S.setsec_kb_open_failed), Toast.LENGTH_SHORT).show();
        }
    }

    private static String keyBridgeScopeLabel(int scopeId) {
        switch (scopeId) {
            case KeyBridgeLogic.SCOPE_OFF:       return I18n.t(S.setsec_kb_scope_off_title);
            case KeyBridgeLogic.SCOPE_EXTENDED:  return I18n.t(S.setsec_kb_scope_ext_title);
            case KeyBridgeLogic.SCOPE_ALL:       return I18n.t(S.setsec_kb_scope_all_title);
            case KeyBridgeLogic.SCOPE_SHORTCUTS:
            default:                             return I18n.t(S.setsec_kb_scope_short_title);
        }
    }

    private void renderKeyBridgeSection(FormBuilder form, Activity act, UiKit.Palette p) {
        KeyBridgeClient.StatusSnapshot snap = KeyBridgeClient.getInstance().getStatusSnapshot(act);
        lastKbState = snap.state;
        lastKbRequestedScope = snap.requestedScope;
        lastKbEffectiveScope = snap.effectiveScope;
        int amberBg = p.dark ? 0xFF3B2A12 : 0xFFFEF3C7;
        int amberFg = p.dark ? 0xFFFBBF24 : 0xFFB45309;

        String pillLabel;
        int pillBg;
        int pillFg;
        String desc;
        switch (snap.state) {
            case CONNECTED:
                pillLabel = I18n.t(S.setsec_kb_state_connected);
                pillBg = p.greenPill;
                pillFg = p.greenPillText;
                desc = I18n.t(S.setsec_kb_state_connected_sub);
                break;
            case CONNECTING:
                pillLabel = I18n.t(S.setsec_kb_state_connecting);
                pillBg = p.accentSoft;
                pillFg = p.accentText;
                desc = I18n.t(S.setsec_kb_state_connecting_sub);
                break;
            case DISABLED_IN_ORONIX:
                pillLabel = I18n.t(S.setsec_kb_state_disabled);
                pillBg = p.surfaceMuted;
                pillFg = p.textSecondary;
                desc = I18n.t(S.setsec_kb_state_disabled_sub);
                break;
            case SIGNATURE_MISMATCH:
                pillLabel = I18n.t(S.setsec_kb_state_mismatch);
                pillBg = p.dangerSoft;
                pillFg = p.danger;
                desc = I18n.t(S.setsec_kb_state_mismatch_sub);
                break;
            case NOT_ENABLED:
                pillLabel = I18n.t(S.setsec_kb_state_not_enabled);
                pillBg = amberBg;
                pillFg = amberFg;
                desc = I18n.t(S.setsec_kb_state_not_enabled_sub);
                break;
            case NOT_INSTALLED:
            default:
                pillLabel = I18n.t(S.setsec_kb_state_not_installed);
                pillBg = p.surfaceMuted;
                pillFg = p.textSecondary;
                desc = I18n.t(S.setsec_kb_state_not_installed_sub);
                break;
        }

        form.header(I18n.t(S.setsec_kb_sec_companion));
        form.surfaceCard(0, card -> {
            LinearLayout head = new LinearLayout(act);
            head.setOrientation(LinearLayout.HORIZONTAL);
            head.setGravity(Gravity.CENTER_VERTICAL);
            head.addView(UiKit.text(act, I18n.t(S.setsec_kb_companion_title), 14.5f, p.textPrimary, UiKit.SANS_BOLD),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            head.addView(UiKit.pill(act, pillLabel, pillBg, pillFg, 0, 24, 11.5f, 999f));
            card.addView(head);

            TextView subTv = UiKit.text(act, desc, 13f, p.textSecondary, UiKit.SANS);
            subTv.setLineSpacing(host.dpPx(2), 1f);
            subTv.setPadding(0, host.dpPx(6), 0, 0);
            card.addView(subTv);

            if (snap.state == KeyBridgeClient.CompanionState.CONNECTED
                    && snap.effectiveScope > KeyBridgeLogic.SCOPE_OFF
                    && snap.requestedScope > snap.effectiveScope) {
                TextView clampHint = UiKit.bannerBox(
                    act,
                    I18n.t(S.setsec_kb_scope_clamped_hint, keyBridgeScopeLabel(snap.effectiveScope)),
                    amberBg,
                    amberFg);
                clampHint.setLineSpacing(host.dpPx(2), 1f);
                card.addView(clampHint, UiKit.lpMatchWrap(act, 10, 0));
            }

            if (snap.installed && snap.signatureValid) {
                LinearLayout btns = UiKit.buttonRow(act);
                LinearLayout a11yBtn = UiKit.tonalButton(act, I18n.t(S.setsec_kb_btn_a11y_settings), 0,
                    snap.serviceEnabledInSettings ? p.surfaceMuted : p.accentSoft,
                    snap.serviceEnabledInSettings ? p.textPrimary : p.accentText,
                    snap.serviceEnabledInSettings ? p.surfacePressed : p.accentPressed);
                a11yBtn.setOnClickListener(v -> SystemSettingsIntents.openAccessibilitySettings(act));
                btns.addView(a11yBtn);

                LinearLayout openBtn = UiKit.tonalButton(act, I18n.t(S.setsec_kb_btn_open_companion), 0,
                    p.surfaceMuted, p.textSecondary, p.surfacePressed);
                openBtn.setOnClickListener(v -> openKeyBridgeCompanion(act));
                btns.addView(openBtn, UiKit.lpWrap(act, 8, 0, 0, 0));

                card.addView(btns, UiKit.lpMatchWrap(act, 12, 0));
            }
        });

        UpdateHubStore.HubSnapshot hubSnap = UpdateHubStore.getCachedSnapshot();
        ComponentHubLogic.ComponentStatus kbHubSt = hubSnap != null
            ? hubSnap.byId(UpdateManifestLogic.ID_KEYBRIDGE) : null;
        boolean kbUpdAvail = kbHubSt != null
            && kbHubSt.state == ComponentHubLogic.InstallState.UPDATE_AVAILABLE;
        String kbManageSub;
        String kbManageVal;
        if (kbUpdAvail) {
            String ver = ComponentsActivity.formatVerTag(kbHubSt.availableVersion, UpdateManifestLogic.ID_KEYBRIDGE);
            kbManageSub = I18n.t(S.setsec_kb_manage_sub_upd, !ver.isEmpty() ? ver : I18n.t(S.common_update));
            kbManageVal = !ver.isEmpty() ? I18n.t(S.setsec_kb_manage_upd, ver) : I18n.t(S.common_update);
        } else if (!snap.installed) {
            kbManageSub = I18n.t(S.setsec_kb_manage_sub_install);
            kbManageVal = I18n.t(S.setsec_kb_manage_install);
        } else {
            kbManageSub = I18n.t(S.setsec_kb_manage_sub_manage);
            kbManageVal = I18n.t(S.setsec_kb_manage_manage);
        }
        form.card(10, card -> card
            .nav(I18n.t(S.setsec_kb_manage_title), kbManageSub, kbManageVal,
                () -> act.startActivity(ComponentsActivity.intent(act))));

        List<FormBuilder.RadioOption> scopeOpts = Arrays.asList(
            FormBuilder.RadioOption.of(KeyBridgeLogic.SCOPE_KEY_OFF,
                I18n.t(S.setsec_kb_scope_off_title), I18n.t(S.setsec_kb_scope_off_sub)),
            FormBuilder.RadioOption.of(KeyBridgeLogic.SCOPE_KEY_SHORTCUTS,
                I18n.t(S.setsec_kb_scope_short_title), I18n.t(S.setsec_kb_scope_short_sub)),
            FormBuilder.RadioOption.of(KeyBridgeLogic.SCOPE_KEY_EXTENDED,
                I18n.t(S.setsec_kb_scope_ext_title), I18n.t(S.setsec_kb_scope_ext_sub)),
            FormBuilder.RadioOption.of(KeyBridgeLogic.SCOPE_KEY_ALL,
                I18n.t(S.setsec_kb_scope_all_title), I18n.t(S.setsec_kb_scope_all_sub))
        );
        form.radioSection(I18n.t(S.setsec_kb_scope_sec), scopeOpts, snap.scope, key -> {
            if (KeyBridgeLogic.SCOPE_KEY_ALL.equals(key)) {
                UiKit.styledConfirmDialog(act, p,
                    I18n.t(S.setsec_kb_scope_all_confirm_title),
                    I18n.t(S.setsec_kb_scope_all_confirm_msg),
                    I18n.t(S.setsec_kb_scope_all_confirm_btn), false, () -> {
                        PrefsStore.setKeyBridgeScope(act, key);
                        KeyBridgeClient.getInstance().onConfigChanged(act);
                        host.render();
                    });
                return;
            }
            PrefsStore.setKeyBridgeScope(act, key);
            KeyBridgeClient.getInstance().onConfigChanged(act);
            host.render();
        });
    }

    private void renderKeybindings(FormBuilder form) {
        Activity act = host.activity();
        UiKit.Palette p = host.palette();
        host.page().setTitle(I18n.t(S.main_set_keybindings));
        host.page().setSubtitle(I18n.t(S.setsec_kbd_sub));

        KeybindingLogic.Config cfg = PrefsStore.getKeybindings(act);

        form.banner(I18n.t(S.setsec_kbd_info_banner), p.accentSoft, p.accentText, 6, 4);

        /* 1. Link to unified Input Method (IME) settings */
        form.card(8, card -> card.nav(
            I18n.t(S.main_set_ime_mode),
            I18n.t(S.setsec_kbd_ime_nav_sub),
            PrefsStore.imeSummary(act),
            () -> act.startActivity(SettingsSectionActivity.intent(act, SettingsSectionActivity.SECTION_IME_MODE))));

        /* 2. Host Shortcuts */
        form.section(I18n.t(S.setsec_kbd_sec_shortcuts), card -> {
            for (KeybindingLogic.Action action : KeybindingLogic.Action.values()) {
                KeybindingLogic.KeyChord chord = cfg.chordFor(action);
                String val = chord.isDisabled() ? I18n.t(S.common_disabled) : chord.format();
                String title = actionTitle(action);
                String sub = actionSubtitle(action);
                card.nav(title, sub, val, () -> KeyRecorderDialog.show(
                    act, p, cfg, action, title, sub, this::saveKeybindings));
            }
        });

        /* 3. Physical Key Remapping */
        form.section(I18n.t(S.setsec_kbd_sec_remap), card -> {
            for (KeybindingLogic.RemapSlot slot : KeybindingLogic.RemapSlot.values()) {
                int curDst = cfg.remapFor(slot.srcEvdev);
                String slotTitle = remapSlotTitle(slot);
                String slotSub = remapSlotSubtitle(slot);
                String curLabel = remapTargetLabel(slot, curDst);
                card.nav(slotTitle, slotSub, curLabel, () -> {
                    int[] targets = slot.allowedTargets();
                    List<SelectionDialog.Option> opts = new ArrayList<>(targets.length);
                    for (int dst : targets) {
                        String optSub = dst == KeybindingLogic.EVDEV_DISABLED
                            ? I18n.t(S.setsec_kbd_remap_disabled_sub) : null;
                        opts.add(SelectionDialog.Option.of(
                            Integer.toString(dst), remapTargetLabel(slot, dst), optSub));
                    }
                    SelectionDialog.showSingleChoice(
                        act, p, slotTitle, slotSub, opts, Integer.toString(curDst), opt -> {
                            int dst;
                            try {
                                dst = Integer.parseInt(opt.key);
                            } catch (NumberFormatException ignored) {
                                return;
                            }
                            saveKeybindings(cfg.withRemap(slot.srcEvdev, dst));
                        });
                });
            }
        });

        /* 4. KeyBridge Companion Status & Scope */
        renderKeyBridgeSection(form, act, p);

        /* 5. Reset */
        form.section(I18n.t(S.setsec_kbd_sec_reset), card -> card
            .action(I18n.t(S.setsec_kbd_reset_title), I18n.t(S.setsec_kbd_reset_sub), true, () -> {
                if (cfg.isDefault()) {
                    Toast.makeText(act, I18n.t(S.setsec_kbd_already_default), Toast.LENGTH_SHORT).show();
                    return;
                }
                UiKit.styledConfirmDialog(act, p,
                    I18n.t(S.setsec_kbd_reset_confirm_title),
                    I18n.t(S.setsec_kbd_reset_confirm_msg),
                    I18n.t(S.common_reset), true, () -> {
                        PrefsStore.resetKeybindings(act);
                        KeyBridgeClient.getInstance().onConfigChanged(act);
                        Toast.makeText(act, I18n.t(S.setsec_kbd_reset_done), Toast.LENGTH_SHORT).show();
                        host.render();
                    });
            }));

        form.footer(I18n.t(S.setsec_kbd_footer));
    }

    /* ======================== GAMEPAD ======================== */

    private void renderGamepad(FormBuilder form) {
        Activity act = host.activity();
        UiKit.Palette p = host.palette();
        host.page().setTitle(I18n.t(S.main_set_gamepad));
        host.page().setSubtitle(I18n.t(S.setsec_gamepad_sub));

        form.section(I18n.t(S.setsec_gamepad_sec_options), card -> card
            .toggle(I18n.t(S.setsec_gamepad_bridge_title), I18n.t(S.setsec_gamepad_bridge_sub),
                PrefsStore.isGamepadEnabled(act), on -> {
                    PrefsStore.setGamepadEnabled(act, on);
                    GamepadServer.setEnabled(act, on);
                    host.render();
                })
            .toggle(I18n.t(S.setsec_gamepad_rumble_title), I18n.t(S.setsec_gamepad_rumble_sub),
                PrefsStore.isGamepadRumbleEnabled(act), on -> {
                    PrefsStore.setGamepadRumbleEnabled(act, on);
                    GamepadServer.setRumbleEnabled(on);
                }));

        List<GamepadServer.DeviceInfo> devs = GamepadServer.listDevices();
        form.section(I18n.t(S.setsec_gamepad_sec_devices), card -> {
            if (devs.isEmpty()) {
                card.info(I18n.t(S.setsec_gamepad_empty_title), I18n.t(S.setsec_gamepad_empty_sub));
                return;
            }
            for (GamepadServer.DeviceInfo d : devs) {
                String motorSub;
                if (d.motorCount >= 2) {
                    motorSub = I18n.t(S.setsec_gamepad_dev_motors_dual, d.slot, d.motorCount);
                } else if (d.motorCount == 1) {
                    motorSub = I18n.t(S.setsec_gamepad_dev_motors_single, d.slot);
                } else {
                    motorSub = I18n.t(S.setsec_gamepad_dev_motors_none, d.slot);
                }
                LinearLayout testBtn = UiKit.compactTonalButton(act, I18n.t(S.setsec_gamepad_test_btn), 0,
                    d.rumbleSupported ? p.accentSoft : p.surfaceMuted,
                    d.rumbleSupported ? p.accentText : p.textTertiary,
                    d.rumbleSupported ? p.accentPressed : p.surfacePressed);
                testBtn.setEnabled(d.rumbleSupported);
                testBtn.setAlpha(d.rumbleSupported ? 1f : 0.55f);
                testBtn.setOnClickListener(v -> {
                    boolean ok = GamepadServer.testRumble(d.slot, 48000, 32000, 350);
                    Toast.makeText(act,
                        I18n.t(ok ? S.setsec_gamepad_test_ok : S.setsec_gamepad_test_failed, d.name),
                        Toast.LENGTH_SHORT).show();
                });
                card.info(d.name, motorSub, testBtn);
            }
        });

        LinearLayout refreshBtn = UiKit.compactTonalButton(act, I18n.t(S.common_refresh), R.drawable.ic_refresh,
            p.surfaceMuted, p.textPrimary, p.surfacePressed);
        refreshBtn.setOnClickListener(v -> host.render());
        form.addWrapView(refreshBtn, 12)
            .footer(I18n.t(S.setsec_gamepad_footer));
    }
}
