package today.honkai.oronix.ui;

import android.app.Activity;
import android.content.Context;
import android.hardware.input.InputManager;
import android.widget.LinearLayout;
import android.widget.Toast;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import today.honkai.oronix.GamepadServer;
import today.honkai.oronix.I18n;
import today.honkai.oronix.R;
import today.honkai.oronix.S;
import today.honkai.oronix.WaylandServer;
import today.honkai.oronix.core.PrefsStore;
import today.honkai.oronix.display.ExternalDisplayController;
import today.honkai.oronix.display.ViewportLayoutLogic;
import today.honkai.oronix.input.ImePolicyLogic;
import today.honkai.oronix.input.KeybindingLogic;

/**
 * Input-related settings sections: IME Mode, Back Button Mode, Input Controls, and Gamepad.
 */
final class SettingsInputSection implements SettingsSectionActivity.SectionController {
    private static final float[] TRACKPAD_SENS_VALS = { 0.5f, 0.8f, 1.0f, 1.5f, 2.5f };
    private static final String[] TRACKPAD_SENS_LABELS = { "0.5x", "0.8x", "1.0x", "1.5x", "2.5x" };

    private final SettingsSectionActivity.Host host;

    private boolean gamepadListenerRegistered;
    private final InputManager.InputDeviceListener gamepadInputListener = new InputManager.InputDeviceListener() {
        @Override public void onInputDeviceAdded(int deviceId) { refreshGamepadSection(); }
        @Override public void onInputDeviceRemoved(int deviceId) { refreshGamepadSection(); }
        @Override public void onInputDeviceChanged(int deviceId) { refreshGamepadSection(); }
    };
    private final Runnable gamepadServerListener = this::refreshGamepadSection;

    SettingsInputSection(SettingsSectionActivity.Host host) {
        this.host = host;
    }

    @Override
    public void onResume(String section) {
        if (SettingsSectionActivity.SECTION_GAMEPAD.equals(section)) {
            registerGamepadListeners();
            host.render();
        }
    }

    @Override
    public void onPause(String section) {
        unregisterGamepadListeners();
    }

    @Override
    public void onDestroy(String section) {
        unregisterGamepadListeners();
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
        host.page().setTitle(I18n.t(S.main_set_ime_mode));
        host.page().setSubtitle(I18n.t(S.setsec_ime_sub));

        List<FormBuilder.RadioOption> opts = Arrays.asList(
            FormBuilder.RadioOption.of(ImePolicyLogic.IME_MODE_RESIZE,
                I18n.t(S.setsec_ime_resize_title), I18n.t(S.setsec_ime_resize_sub)),
            FormBuilder.RadioOption.of(ImePolicyLogic.IME_MODE_OVERLAY,
                I18n.t(S.distro_ime_overlay), I18n.t(S.setsec_ime_overlay_sub))
        );
        form.radioCard(6, opts, PrefsStore.getImeMode(act), key -> {
            PrefsStore.setImeMode(act, key);
            WaylandServer.refreshDisplaySettings();
            host.render();
        });

        List<FormBuilder.RadioOption> hwKbdOpts = Arrays.asList(
            FormBuilder.RadioOption.of(PrefsStore.EXT_HW_KBD_ANDROID_IME,
                I18n.t(S.setsec_ime_hw_kbd_android_title), I18n.t(S.setsec_ime_hw_kbd_android_sub)),
            FormBuilder.RadioOption.of(PrefsStore.EXT_HW_KBD_DIRECT,
                I18n.t(S.setsec_ime_hw_kbd_direct_title), I18n.t(S.setsec_ime_hw_kbd_direct_sub))
        );
        form.radioSection(I18n.t(S.setsec_ime_sec_hw_kbd), hwKbdOpts, PrefsStore.getLocalHwKbdMode(act), key -> {
            PrefsStore.setLocalHwKbdMode(act, key);
            WaylandServer.refreshDisplaySettings();
            host.render();
        }).footer(I18n.t(S.setsec_ime_footer));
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
            default:               return a.id;
        }
    }

    private static String actionSubtitle(KeybindingLogic.Action a) {
        switch (a) {
            case UNLOCK_POINTER:   return I18n.t(S.setsec_kbd_act_unlock_sub);
            case EXT_CYCLE_WINDOW: return I18n.t(S.setsec_kbd_act_cycle_sub);
            case EXT_START_MENU:   return I18n.t(S.setsec_kbd_act_menu_sub);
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
        WaylandServer.refreshDisplaySettings();
        ExternalDisplayController.getInstance().notifySettingsChanged();
        host.render();
    }

    private void renderKeybindings(FormBuilder form) {
        Activity act = host.activity();
        UiKit.Palette p = host.palette();
        host.page().setTitle(I18n.t(S.main_set_keybindings));
        host.page().setSubtitle(I18n.t(S.setsec_kbd_sub));

        KeybindingLogic.Config cfg = PrefsStore.getKeybindings(act);

        form.banner(I18n.t(S.setsec_kbd_info_banner), p.accentSoft, p.accentText, 6, 4);

        /* 1. Host Shortcuts */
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

        /* 2. Physical Key Remapping */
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

        /* 3. Reset */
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
                        WaylandServer.refreshDisplaySettings();
                        ExternalDisplayController.getInstance().notifySettingsChanged();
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
