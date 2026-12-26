package today.honkai.oronix.ui;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import java.util.HashSet;
import java.util.Set;
import today.honkai.oronix.I18n;
import today.honkai.oronix.LinuxService;
import today.honkai.oronix.S;
import today.honkai.oronix.core.ComponentHubLogic;
import today.honkai.oronix.core.PrefsStore;
import today.honkai.oronix.core.UpdateManifestLogic;
import today.honkai.oronix.platform.UpdateHubStore;
import today.honkai.oronix.usb.UsbBridgeClient;
import today.honkai.oronix.usb.UsbBridgeLogic;

/**
 * Controller for {@link SettingsSectionActivity#SECTION_USB}:
 * companion status card, zero-wake USB Bridge toggle, live connected USB device list with
 * off-UI-thread authorization, and usage tips.
 */
final class SettingsUsbSection implements SettingsSectionActivity.SectionController {
    private static final long UI_PERM_WAIT_MS = 60_000L;

    private final SettingsSectionActivity.Host host;
    private final Set<UsbBridgeLogic.BusDev> pendingAuthDevices = new HashSet<>();
    private final UsbBridgeClient.Listener usbListener;
    private final Runnable hubListener;

    SettingsUsbSection(SettingsSectionActivity.Host host) {
        this.host = host;
        this.usbListener = reasonCode ->
            host.uiHandler().post(() -> {
                if (host.isAlive()) host.render();
            });
        this.hubListener = () ->
            host.uiHandler().post(() -> {
                if (host.isAlive()) host.render();
            });
    }

    @Override
    public void onResume(String section) {
        Activity act = host.activity();
        UsbBridgeClient.getInstance().addListener(act, usbListener);
        if (PrefsStore.isUsbBridgeEnabled(act)) {
            UsbBridgeClient.getInstance().refreshDevices(act);
        }
        UpdateHubStore.addListener(hubListener);
        UpdateHubStore.refreshSnapshotAsync(act);
        host.render();
    }

    @Override
    public void onPause(String section) {
        UsbBridgeClient.getInstance().removeListener(usbListener);
        UpdateHubStore.removeListener(hubListener);
    }

    @Override
    public void onDestroy(String section) {
        UsbBridgeClient.getInstance().removeListener(usbListener);
        UpdateHubStore.removeListener(hubListener);
    }

    @Override
    public void render(String section, FormBuilder form) {
        Activity act = host.activity();
        UiKit.Palette p = host.palette();
        host.page().setTitle(I18n.t(S.main_set_usb));
        host.page().setSubtitle(I18n.t(S.setsec_usb_sub));

        UsbBridgeClient.StatusSnapshot snap = UsbBridgeClient.getInstance().getStatusSnapshot(act);
        int amberBg = p.dark ? 0xFF3B2A12 : 0xFFFEF3C7;
        int amberFg = p.dark ? 0xFFFBBF24 : 0xFFB45309;

        String pillLabel;
        int pillBg;
        int pillFg;
        String desc;
        switch (snap.state) {
            case CONNECTED:
                pillLabel = I18n.t(S.setsec_usb_state_connected);
                pillBg = p.greenPill;
                pillFg = p.greenPillText;
                desc = I18n.t(S.setsec_usb_state_connected_sub,
                    Math.max(1, snap.protocolVersion),
                    policyLabel(snap.policy));
                break;
            case CONNECTING:
                pillLabel = I18n.t(S.setsec_usb_state_connecting);
                pillBg = p.accentSoft;
                pillFg = p.accentText;
                desc = I18n.t(S.setsec_usb_state_connecting_sub);
                break;
            case COMPANION_POLICY_OFF:
                pillLabel = I18n.t(S.setsec_usb_state_policy_off);
                pillBg = amberBg;
                pillFg = amberFg;
                desc = snap.packageDisabled
                    ? I18n.t(S.setsec_usb_state_pkg_disabled_sub)
                    : I18n.t(S.setsec_usb_state_policy_off_sub);
                break;
            case DISABLED_IN_ORONIX:
                pillLabel = I18n.t(S.setsec_usb_state_disabled);
                pillBg = p.surfaceMuted;
                pillFg = p.textSecondary;
                desc = I18n.t(S.setsec_usb_state_disabled_sub);
                break;
            case SIGNATURE_MISMATCH:
                pillLabel = I18n.t(S.setsec_usb_state_mismatch);
                pillBg = p.dangerSoft;
                pillFg = p.danger;
                desc = I18n.t(S.setsec_usb_state_mismatch_sub);
                break;
            case NOT_INSTALLED:
            default:
                pillLabel = I18n.t(S.setsec_usb_state_not_installed);
                pillBg = p.surfaceMuted;
                pillFg = p.textSecondary;
                desc = I18n.t(S.setsec_usb_state_not_installed_sub);
                break;
        }

        /* 1. Companion Status Card */
        form.header(I18n.t(S.setsec_usb_sec_companion), 4);
        form.surfaceCard(0, card -> {
            LinearLayout head = new LinearLayout(act);
            head.setOrientation(LinearLayout.HORIZONTAL);
            head.setGravity(Gravity.CENTER_VERTICAL);
            head.addView(UiKit.text(act, I18n.t(S.setsec_comp_usb_title), 14.5f, p.textPrimary, UiKit.SANS_BOLD),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            head.addView(UiKit.pill(act, pillLabel, pillBg, pillFg, 0, 24, 11.5f, 999f));
            card.addView(head);

            TextView subTv = UiKit.text(act, desc, 13f, p.textSecondary, UiKit.SANS);
            subTv.setLineSpacing(host.dpPx(2), 1f);
            subTv.setPadding(0, host.dpPx(6), 0, 0);
            card.addView(subTv);

            LinearLayout btns = UiKit.buttonRow(act);
            if (snap.installed && snap.signatureValid && !snap.packageDisabled) {
                LinearLayout openBtn = UiKit.tonalButton(act, I18n.t(S.setsec_usb_btn_open_companion), 0,
                    snap.state == UsbBridgeClient.CompanionState.COMPANION_POLICY_OFF
                        ? p.accentSoft : p.surfaceMuted,
                    snap.state == UsbBridgeClient.CompanionState.COMPANION_POLICY_OFF
                        ? p.accentText : p.textPrimary,
                    snap.state == UsbBridgeClient.CompanionState.COMPANION_POLICY_OFF
                        ? p.accentPressed : p.surfacePressed);
                openBtn.setOnClickListener(v -> openUsbBridgeCompanion(act));
                btns.addView(openBtn);

                if (snap.enabledInOronix) {
                    LinearLayout refreshBtn = UiKit.tonalButton(act, I18n.t(S.setsec_usb_btn_refresh), 0,
                        p.surfaceMuted, p.textSecondary, p.surfacePressed);
                    refreshBtn.setOnClickListener(v -> UsbBridgeClient.getInstance().refreshDevices(act));
                    btns.addView(refreshBtn, UiKit.lpWrap(act, 8, 0, 0, 0));
                }
            } else {
                LinearLayout getBtn = UiKit.tonalButton(act, I18n.t(S.setsec_usb_btn_get_companion), 0,
                    p.accentSoft, p.accentText, p.accentPressed);
                getBtn.setOnClickListener(v -> act.startActivity(ComponentsActivity.intent(act)));
                btns.addView(getBtn);
            }
            card.addView(btns, UiKit.lpMatchWrap(act, 12, 0));
        });

        /* Quick link to Components Hub for install/update/details */
        UpdateHubStore.HubSnapshot hubSnap = UpdateHubStore.getCachedSnapshot();
        ComponentHubLogic.ComponentStatus usbHubSt = hubSnap != null
            ? hubSnap.byId(UpdateManifestLogic.ID_USBBRIDGE) : null;
        boolean usbUpdAvail = usbHubSt != null
            && usbHubSt.state == ComponentHubLogic.InstallState.UPDATE_AVAILABLE;
        String manageSub;
        String manageVal;
        if (usbUpdAvail) {
            String ver = ComponentsActivity.formatVerTag(usbHubSt.availableVersion, UpdateManifestLogic.ID_USBBRIDGE);
            manageSub = I18n.t(S.setsec_usb_manage_sub_upd, !ver.isEmpty() ? ver : I18n.t(S.common_update));
            manageVal = !ver.isEmpty() ? I18n.t(S.setsec_kb_manage_upd, ver) : I18n.t(S.common_update);
        } else if (!snap.installed) {
            manageSub = I18n.t(S.setsec_usb_manage_sub_install);
            manageVal = I18n.t(S.setsec_kb_manage_install);
        } else {
            manageSub = I18n.t(S.setsec_usb_manage_sub_manage);
            manageVal = I18n.t(S.setsec_kb_manage_manage);
        }
        form.card(10, card -> card
            .nav(I18n.t(S.setsec_usb_manage_title), manageSub, manageVal,
                () -> act.startActivity(ComponentsActivity.intent(act))));

        /* 2. Enable Toggle */
        boolean enabled = PrefsStore.isUsbBridgeEnabled(act);
        form.section(I18n.t(S.setsec_usb_sec_options), card -> card
            .toggle(I18n.t(S.setsec_usb_enable_title), I18n.t(S.setsec_usb_enable_sub),
                enabled, on -> {
                    PrefsStore.setUsbBridgeEnabled(act, on);
                    UsbBridgeClient.getInstance().onConfigChanged(act);
                    if (on) {
                        UsbBridgeClient.getInstance().refreshDevices(act);
                    }
                    if (LinuxService.runningCount() > 0) {
                        Toast.makeText(act, I18n.t(S.setsec_usb_restart_hint_toast), Toast.LENGTH_LONG).show();
                    }
                    host.render();
                }));

        /* 3. Connected USB Devices (only when enabled & companion verified) */
        if (enabled && snap.installed && snap.signatureValid && !snap.packageDisabled) {
            form.section(I18n.t(S.setsec_usb_sec_devices), card -> {
                if (snap.state == UsbBridgeClient.CompanionState.COMPANION_POLICY_OFF) {
                    card.info(I18n.t(S.setsec_usb_state_policy_off), I18n.t(S.setsec_usb_state_policy_off_sub));
                    return;
                }
                if (snap.state != UsbBridgeClient.CompanionState.CONNECTED) {
                    card.info(I18n.t(S.setsec_usb_state_connecting), I18n.t(S.setsec_usb_state_connecting_sub));
                    return;
                }
                if (snap.devices.isEmpty()) {
                    card.info(I18n.t(S.setsec_usb_empty_title), I18n.t(S.setsec_usb_empty_sub));
                    return;
                }
                for (UsbBridgeLogic.UsbDeviceInfo d : snap.devices) {
                    UsbBridgeLogic.BusDev key = new UsbBridgeLogic.BusDev(d.busNum, d.devNum);
                    StringBuilder devSub = new StringBuilder();
                    devSub.append(d.devicePath()).append(" \u00b7 ").append(d.vidPidHex());
                    if (!d.serial.isEmpty()) {
                        devSub.append(" \u00b7 ").append(d.serial);
                    }
                    if (d.hasPermission) {
                        card.info(d.displayLabel(), devSub.toString(),
                            UiKit.pill(act, I18n.t(S.setsec_usb_perm_authorized),
                                p.greenPill, p.greenPillText, 0, 24, 11.5f, 999f));
                    } else {
                        boolean inFlight = pendingAuthDevices.contains(key);
                        LinearLayout authBtn = UiKit.compactTonalButton(act,
                            inFlight ? I18n.t(S.setsec_usb_btn_authorizing) : I18n.t(S.setsec_usb_btn_authorize),
                            0,
                            inFlight ? p.surfaceMuted : p.accentSoft,
                            inFlight ? p.textSecondary : p.accentText,
                            inFlight ? p.surfacePressed : p.accentPressed);
                        authBtn.setEnabled(!inFlight);
                        authBtn.setOnClickListener(v -> requestDevicePermissionAsync(act, d));
                        card.row(d.displayLabel(), devSub.toString(), authBtn,
                            inFlight ? null : () -> requestDevicePermissionAsync(act, d));
                    }
                }
            });
        }

        /* 4. Usage Tip */
        form.footer(I18n.t(S.setsec_usb_footer));
    }

    private void requestDevicePermissionAsync(Activity act, UsbBridgeLogic.UsbDeviceInfo dev) {
        UsbBridgeLogic.BusDev key = new UsbBridgeLogic.BusDev(dev.busNum, dev.devNum);
        if (!pendingAuthDevices.add(key)) return;
        host.render();
        Context app = act.getApplicationContext();
        AsyncActionRunner.runAsync(act,
            () -> UsbBridgeClient.getInstance().requestPermissionAndWait(
                app, dev.busNum, dev.devNum, UI_PERM_WAIT_MS),
            res -> {
                pendingAuthDevices.remove(key);
                int code = res != null ? res : UsbBridgeLogic.PERM_DENIED_OR_DISABLED;
                if (code == UsbBridgeLogic.PERM_GRANTED) {
                    Toast.makeText(act, I18n.t(S.setsec_usb_auth_granted), Toast.LENGTH_SHORT).show();
                    UsbBridgeClient.getInstance().refreshDevices(app);
                } else if (code == UsbBridgeLogic.PERM_PROMPT_SHOWN) {
                    Toast.makeText(act, I18n.t(S.setsec_usb_auth_timeout), Toast.LENGTH_SHORT).show();
                } else if (code == UsbBridgeLogic.PERM_NO_DEVICE) {
                    Toast.makeText(act, I18n.t(S.setsec_usb_auth_gone), Toast.LENGTH_SHORT).show();
                } else {
                    Toast.makeText(act, I18n.t(S.setsec_usb_auth_denied), Toast.LENGTH_SHORT).show();
                }
                if (host.isAlive()) host.render();
            },
            err -> {
                pendingAuthDevices.remove(key);
                Toast.makeText(act, I18n.t(S.setsec_usb_auth_denied), Toast.LENGTH_SHORT).show();
                if (host.isAlive()) host.render();
            });
    }

    private static void openUsbBridgeCompanion(Activity act) {
        try {
            Intent intent = new Intent();
            intent.setComponent(new ComponentName(
                UsbBridgeLogic.COMPANION_PACKAGE, UsbBridgeLogic.SETUP_ACTIVITY_CLASS));
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            act.startActivity(intent);
        } catch (Throwable ignored) {
            Toast.makeText(act, I18n.t(S.setsec_usb_open_failed), Toast.LENGTH_SHORT).show();
        }
    }

    private static String policyLabel(int policy) {
        if (policy == UsbBridgeLogic.POLICY_ALLOW_ATTACH) {
            return I18n.t(S.setsec_usb_policy_allow_attach);
        }
        if (policy == UsbBridgeLogic.POLICY_OFF) {
            return I18n.t(S.setsec_usb_policy_off);
        }
        return I18n.t(S.setsec_usb_policy_ask);
    }
}
