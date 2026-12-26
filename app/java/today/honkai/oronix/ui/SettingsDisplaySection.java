package today.honkai.oronix.ui;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Typeface;
import android.net.Uri;
import android.text.InputType;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import java.util.Arrays;
import java.util.List;
import today.honkai.oronix.BuildFlags;
import today.honkai.oronix.I18n;
import today.honkai.oronix.LinuxService;
import today.honkai.oronix.R;
import today.honkai.oronix.S;
import today.honkai.oronix.WaylandServer;
import today.honkai.oronix.core.ComponentHubLogic;
import today.honkai.oronix.core.PrefsStore;
import today.honkai.oronix.core.UpdateManifestLogic;
import today.honkai.oronix.display.ExternalDisplayController;
import today.honkai.oronix.display.ExternalDisplayLogic;
import today.honkai.oronix.display.HudLogic;
import today.honkai.oronix.display.ViewportLayoutLogic;
import today.honkai.oronix.display.WaylandDesktopActivity;
import today.honkai.oronix.input.GraphicsTabletLogic;
import today.honkai.oronix.input.ImePolicyLogic;
import today.honkai.oronix.input.KeyBridgeClient;
import today.honkai.oronix.platform.CastAtlasLogic;
import today.honkai.oronix.platform.CastProtocolLogic;
import today.honkai.oronix.platform.CastServer;
import today.honkai.oronix.platform.UpdateHubStore;
import today.honkai.oronix.portal.PortalBridge;

/**
 * Display-related settings sections: Status Bar, Display Cutout, External Display, and Performance HUD.
 */
final class SettingsDisplaySection implements SettingsSectionActivity.SectionController {
    private final SettingsSectionActivity.Host host;

    private TextView cutoutDetectTv;
    private String cutoutDraft = "";
    private boolean hubListenerRegistered;

    private final ExternalDisplayController.ExternalDisplayListener extDisplayListener = this::onExternalDisplayChanged;
    private final Runnable castStatusListener = this::onExternalDisplayChanged;
    private final Runnable hubListener = this::onExternalDisplayChanged;

    SettingsDisplaySection(SettingsSectionActivity.Host host) {
        this.host = host;
    }

    private void onExternalDisplayChanged() {
        if (host.isAlive()) host.render();
    }

    @Override
    public void onCreate(String section) {
        if (SettingsSectionActivity.SECTION_CUTOUT.equals(section)) {
            int cut = PrefsStore.getCutoutMaxDp(host.activity());
            if (cut > 0 && cut != 36 && cut != 48 && cut != 64) {
                cutoutDraft = Integer.toString(cut);
            }
            host.page().root.post(this::refreshCutoutHint);
        }
    }

    @Override
    public void onResume(String section) {
        if (SettingsSectionActivity.SECTION_EXT_DISPLAY.equals(section)) {
            Activity act = host.activity();
            ExternalDisplayController.getInstance().ensureMonitoring(act);
            ExternalDisplayController.getInstance().addListener(extDisplayListener);
            host.render();
        } else if (SettingsSectionActivity.SECTION_AQUICAST.equals(section)) {
            Activity act = host.activity();
            CastServer.addStatusListener(castStatusListener);
            registerHubListener(act);
            host.render();
        } else if (SettingsSectionActivity.SECTION_CUTOUT.equals(section)) {
            host.page().root.post(this::refreshCutoutHint);
        } else if (SettingsSectionActivity.SECTION_DESKTOP_MODE.equals(section)) {
            host.render();
        }
    }

    private void registerHubListener(Activity act) {
        if (!hubListenerRegistered) {
            hubListenerRegistered = true;
            UpdateHubStore.addListener(hubListener);
        }
        UpdateHubStore.refreshSnapshotAsync(act);
    }

    @Override
    public void onPause(String section) {
        unregisterListeners();
    }

    @Override
    public void onDestroy(String section) {
        unregisterListeners();
    }

    @Override
    public void onConfigurationChanged(String section) {
        if (SettingsSectionActivity.SECTION_CUTOUT.equals(section)) {
            host.page().root.post(this::refreshCutoutHint);
        }
    }

    private void unregisterListeners() {
        ExternalDisplayController.getInstance().removeListener(extDisplayListener);
        CastServer.removeStatusListener(castStatusListener);
        if (hubListenerRegistered) {
            hubListenerRegistered = false;
            UpdateHubStore.removeListener(hubListener);
        }
    }

    @Override
    public void render(String section, FormBuilder form) {
        cutoutDetectTv = null;
        switch (section) {
            case SettingsSectionActivity.SECTION_DESKTOP_MODE:
                renderDesktopMode(form);
                break;
            case SettingsSectionActivity.SECTION_CUTOUT:
                renderCutout(form);
                break;
            case SettingsSectionActivity.SECTION_FILE_DIALOG:
                renderFileDialog(form);
                break;
            case SettingsSectionActivity.SECTION_EXT_DISPLAY:
                renderExtDisplay(form);
                break;
            case SettingsSectionActivity.SECTION_AQUICAST:
                renderAquicast(form);
                break;
            case SettingsSectionActivity.SECTION_HUD:
                renderHud(form);
                break;
            case SettingsSectionActivity.SECTION_STATUS_BAR:
            default:
                renderStatusBar(form);
                break;
        }
    }

    /* ======================== DESKTOP MODE ======================== */

    private void renderDesktopMode(FormBuilder form) {
        Activity act = host.activity();
        host.page().setTitle(I18n.t(S.main_set_desktop_mode));
        host.page().setSubtitle(I18n.t(S.setsec_desk_sub));

        boolean enabled = PrefsStore.isDesktopModeEnabled(act);
        int curScale = PrefsStore.getDesktopScale120(act);
        int[] scaleVals = { 0, 120, 150, 180, 240 };
        String[] scaleLabels = {
            I18n.t(S.setsec_desk_scale_auto),
            "1.0× (100%)",
            "1.25× (125%)",
            "1.5× (150%)",
            "2.0× (200%)"
        };

        form.section(I18n.t(S.main_set_desktop_mode), card -> card
                .toggle(I18n.t(S.setsec_desk_toggle_title), I18n.t(S.setsec_desk_toggle_sub), enabled, on -> {
                    PrefsStore.setDesktopModeEnabled(act, on);
                    if (!on) WaylandDesktopActivity.closeAndReleaseToMultiWindow();
                    host.render();
                })
                .action(I18n.t(S.setsec_desk_open_btn), I18n.t(S.setsec_desk_open_sub), false,
                    () -> WaylandDesktopActivity.open(act)))
            .section(I18n.t(S.setsec_desk_scale_title), card -> {
                for (int i = 0; i < scaleVals.length; i++) {
                    final int sv = scaleVals[i];
                    boolean selected = (curScale == sv);
                    card.option(scaleLabels[i], null, selected, () -> {
                        if (!selected) {
                            PrefsStore.setDesktopScale120(act, sv);
                            WaylandServer.refreshDisplaySettings();
                            host.render();
                        }
                    });
                }
            })
            .section(I18n.t(S.setsec_desk_shortcuts_sec), card -> card
                .info("Super / Win", I18n.t(S.setsec_desk_sc_super))
                .info("Alt + Tab / Alt + Shift + Tab", I18n.t(S.setsec_desk_sc_alttab))
                .info("Alt + F4", I18n.t(S.setsec_desk_sc_altf4))
                .info("Ctrl + Alt + G", I18n.t(S.setsec_desk_sc_unlock))
                .info(I18n.t(S.setsec_desk_sc_chrome_title), I18n.t(S.setsec_desk_sc_chrome_sub))
                .info(I18n.t(S.setsec_desk_sc_taskbar_title), I18n.t(S.setsec_desk_sc_taskbar_sub))
                .nav(I18n.t(S.main_set_keybindings), I18n.t(S.setsec_desk_sc_a11y_nav_sub),
                    KeyBridgeClient.getInstance().getStatusSnapshot(act).state == KeyBridgeClient.CompanionState.CONNECTED
                        ? I18n.t(S.common_enabled) : I18n.t(S.common_disabled),
                    () -> act.startActivity(SettingsSectionActivity.intent(
                        act, SettingsSectionActivity.SECTION_KEYBINDINGS))))
            .footer(I18n.t(S.setsec_desk_footer));
    }

    /* ======================== STATUS BAR ======================== */

    private void renderStatusBar(FormBuilder form) {
        Activity act = host.activity();
        host.page().setTitle(I18n.t(S.main_set_status_bar));
        host.page().setSubtitle(I18n.t(S.setsec_sb_sub));

        String cur = PrefsStore.getStatusBarMode(act);
        List<FormBuilder.RadioOption> opts = Arrays.asList(
            FormBuilder.RadioOption.of(ViewportLayoutLogic.STATUS_BAR_LANDSCAPE,
                I18n.t(S.setsec_sb_land_title), I18n.t(S.setsec_sb_land_sub)),
            FormBuilder.RadioOption.of(ViewportLayoutLogic.STATUS_BAR_HIDE,
                I18n.t(S.distro_status_bar_hide), I18n.t(S.setsec_sb_hide_sub)),
            FormBuilder.RadioOption.of(ViewportLayoutLogic.STATUS_BAR_SHOW,
                I18n.t(S.distro_status_bar_show), I18n.t(S.setsec_sb_show_sub))
        );
        form.radioCard(6, opts, cur, key -> {
            PrefsStore.setStatusBarMode(act, key);
            WaylandServer.refreshDisplaySettings();
            host.render();
        });
    }

    /* ======================== DISPLAY CUTOUT ======================== */

    private void renderCutout(FormBuilder form) {
        Activity act = host.activity();
        UiKit.Palette p = host.palette();
        host.page().setTitle(I18n.t(S.main_set_cutout));
        host.page().setSubtitle(I18n.t(S.setsec_cut_sub));

        int cur = PrefsStore.getCutoutMaxDp(act);

        form.surfaceCard(6, infoCard -> {
            LinearLayout head = new LinearLayout(act);
            head.setOrientation(LinearLayout.HORIZONTAL);
            head.setGravity(Gravity.CENTER_VERTICAL);
            head.addView(UiKit.text(act, I18n.t(S.setsec_cut_detect_title), 14.5f, p.textPrimary, UiKit.SANS_BOLD),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            head.addView(UiKit.pill(act, PrefsStore.cutoutMaxDpLabel(cur), p.accentSoft, p.accentText, 0, 24, 11.5f, 999f));
            infoCard.addView(head);

            cutoutDetectTv = UiKit.text(act, formatCutoutDetectText(), 13f, p.textSecondary, UiKit.SANS);
            cutoutDetectTv.setPadding(0, host.dpPx(6), 0, 0);
            infoCard.addView(cutoutDetectTv);
        });

        List<FormBuilder.RadioOption> presets = Arrays.asList(
            FormBuilder.RadioOption.of("0", I18n.t(S.distro_cutout_avoid), I18n.t(S.setsec_cut_avoid_sub)),
            FormBuilder.RadioOption.of("36", I18n.t(S.setsec_cut_le_dp, 36), I18n.t(S.setsec_cut_36_sub)),
            FormBuilder.RadioOption.of("48", I18n.t(S.setsec_cut_le_dp, 48), I18n.t(S.setsec_cut_48_sub)),
            FormBuilder.RadioOption.of("64", I18n.t(S.setsec_cut_le_dp, 64), I18n.t(S.setsec_cut_64_sub)),
            FormBuilder.RadioOption.of(Integer.toString(ViewportLayoutLogic.CUTOUT_IGNORE_ALL),
                I18n.t(S.distro_cutout_ignore_all), I18n.t(S.setsec_cut_all_sub))
        );
        form.radioSection(I18n.t(S.setsec_cut_sec_presets), presets, Integer.toString(cur), key -> {
            PrefsStore.setCutoutMaxDp(act, Integer.parseInt(key));
            WaylandServer.refreshDisplaySettings();
            host.render();
        });

        form.header(I18n.t(S.setsec_cut_sec_custom))
            .inlineCustomForm(f -> f
                .topMargin(0)
                .label(I18n.t(S.setsec_cut_custom_label))
                .hint(I18n.t(S.setsec_cut_custom_hint, ViewportLayoutLogic.CUTOUT_MAX_DP_LIMIT))
                .value(cutoutDraft)
                .inputType(InputType.TYPE_CLASS_NUMBER)
                .tip(I18n.t(S.setsec_cut_custom_tip))
                .onDraftChanged(v -> cutoutDraft = v)
                .primary(I18n.t(S.setsec_cut_apply_btn), raw -> {
                    if (raw.isEmpty()) {
                        return I18n.t(S.setsec_cut_err_empty, ViewportLayoutLogic.CUTOUT_MAX_DP_LIMIT);
                    }
                    int parsed;
                    try {
                        parsed = Integer.parseInt(raw);
                    } catch (NumberFormatException e) {
                        return I18n.t(S.setsec_cut_err_nan, ViewportLayoutLogic.CUTOUT_MAX_DP_LIMIT);
                    }
                    if (parsed < 0 || parsed > ViewportLayoutLogic.CUTOUT_MAX_DP_LIMIT) {
                        return I18n.t(S.setsec_cut_err_range, ViewportLayoutLogic.CUTOUT_MAX_DP_LIMIT);
                    }
                    cutoutDraft = Integer.toString(parsed);
                    PrefsStore.setCutoutMaxDp(act, parsed);
                    WaylandServer.refreshDisplaySettings();
                    Toast.makeText(act, I18n.t(S.setsec_cut_applied, PrefsStore.cutoutMaxDpLabel(parsed)),
                        Toast.LENGTH_SHORT).show();
                    host.render();
                    return null;
                }));
    }

    private void refreshCutoutHint() {
        if (cutoutDetectTv != null && host.isAlive()) {
            cutoutDetectTv.setText(formatCutoutDetectText());
        }
    }

    private String formatCutoutDetectText() {
        String hint = UiKit.detectCutoutHint(host.activity());
        return hint.isEmpty() ? I18n.t(S.setsec_cut_none_detected)
            : I18n.t(S.setsec_cut_detected, hint);
    }

    /* ======================== EXTERNAL DISPLAY ======================== */

    private void renderExtDisplay(FormBuilder form) {
        Activity act = host.activity();
        UiKit.Palette p = host.palette();
        host.page().setTitle(I18n.t(S.main_set_ext_display));
        host.page().setSubtitle(I18n.t(S.setsec_ext_sub));

        form.addView(GuideBanners.externalDisplayStatusCard(act, p), 6);

        /* External Display Mode (Auto / Presentation / Native Desktop) */
        List<FormBuilder.RadioOption> extModeOpts = Arrays.asList(
            FormBuilder.RadioOption.of(PrefsStore.EXT_MODE_AUTO,
                I18n.t(S.setsec_ext_mode_auto_title), I18n.t(S.setsec_ext_mode_auto_sub)),
            FormBuilder.RadioOption.of(PrefsStore.EXT_MODE_PRESENTATION,
                I18n.t(S.setsec_ext_mode_pres_title), I18n.t(S.setsec_ext_mode_pres_sub)),
            FormBuilder.RadioOption.of(PrefsStore.EXT_MODE_NATIVE_DESKTOP,
                I18n.t(S.setsec_ext_mode_native_title), I18n.t(S.setsec_ext_mode_native_sub))
        );
        form.radioSection(I18n.t(S.setsec_ext_sec_mode), extModeOpts, PrefsStore.getExtDisplayMode(act), key -> {
            PrefsStore.setExtDisplayMode(act, key);
            ExternalDisplayController.getInstance().notifySettingsChanged();
            host.render();
        });

        /* Behavior */
        String curDockPos = PrefsStore.getExtDockPos(act);
        String[] dockLabels = {
            I18n.t(S.ext_dock_pos_bottom),
            I18n.t(S.ext_dock_pos_top),
            I18n.t(S.ext_dock_pos_left),
            I18n.t(S.ext_dock_pos_right)
        };
        int dockSel = indexOf(ExternalDisplayLogic.DOCK_POSITIONS, curDockPos);

        form.section(I18n.t(S.setsec_ext_sec_behavior), card -> card
            .toggle(I18n.t(S.setsec_ext_auto_project_title), I18n.t(S.setsec_ext_auto_project_sub),
                PrefsStore.isExtAutoProjectEnabled(act), on -> PrefsStore.setExtAutoProjectEnabled(act, on))
            .toggle(I18n.t(S.setsec_ext_oled_dim_title), I18n.t(S.setsec_ext_oled_dim_sub),
                PrefsStore.isExtOledDimEnabled(act), on -> PrefsStore.setExtOledDimEnabled(act, on))
            .segmented(I18n.t(S.setsec_ext_dock_pos_title), dockLabels, dockSel, idx -> {
                String nextPos = ExternalDisplayLogic.DOCK_POSITIONS[idx];
                if (!nextPos.equals(curDockPos)) {
                    PrefsStore.setExtDockPos(act, nextPos);
                    ExternalDisplayController.getInstance().onDockSettingsChanged();
                    host.render();
                }
            }));

        /* Physical Keyboard (External Display Override) */
        List<FormBuilder.RadioOption> hwKbdOpts = Arrays.asList(
            FormBuilder.RadioOption.of("",
                I18n.t(S.setsec_ext_hw_kbd_follow_title),
                I18n.t(S.setsec_ext_hw_kbd_follow_sub, PrefsStore.hwKbdModeLabel(PrefsStore.getLocalHwKbdMode(act)))),
            FormBuilder.RadioOption.of(PrefsStore.EXT_HW_KBD_DIRECT,
                I18n.t(S.setsec_ext_hw_kbd_direct_title), I18n.t(S.setsec_ext_hw_kbd_direct_sub)),
            FormBuilder.RadioOption.of(PrefsStore.EXT_HW_KBD_ANDROID_IME,
                I18n.t(S.setsec_ext_hw_kbd_android_title), I18n.t(S.setsec_ext_hw_kbd_android_sub))
        );
        form.radioSection(I18n.t(S.setsec_ext_sec_hw_kbd), hwKbdOpts, PrefsStore.getExtHwKbdModeOverride(act), key -> {
            PrefsStore.setExtHwKbdMode(act, key);
            ExternalDisplayController.getInstance().onHwKbdSettingsChanged();
            host.render();
        });

        form.card(10, card -> card
            .nav(I18n.t(S.main_set_keybindings), I18n.t(S.setsec_ext_kbd_nav_sub),
                SettingsSectionActivity.keybindingsSummary(act),
                () -> act.startActivity(SettingsSectionActivity.intent(act, SettingsSectionActivity.SECTION_KEYBINDINGS))));

        /* Graphics Tablet (Stylus) */
        String curTabletMode = PrefsStore.getExtTabletMode(act);
        String[] tabletModeLabels = {
            I18n.t(S.setsec_ext_tablet_mode_hybrid),
            I18n.t(S.setsec_ext_tablet_mode_pen_only),
            I18n.t(S.setsec_ext_tablet_mode_off)
        };
        int tabletModeSel = indexOf(GraphicsTabletLogic.MODES, curTabletMode);

        float curAreaScale = PrefsStore.getExtTabletAreaScale(act);
        String[] areaLabels = { "100%", "75%", "50%" };
        int areaSel = nearestIndex(GraphicsTabletLogic.AREA_SCALE_PRESETS, curAreaScale);

        String curCursorStyle = PrefsStore.getExtTabletCursorStyle(act);
        String[] cursorLabels = {
            I18n.t(S.setsec_ext_tablet_cursor_auto),
            I18n.t(S.setsec_ext_tablet_cursor_reticle)
        };
        int cursorSel = indexOf(GraphicsTabletLogic.CURSOR_STYLES, curCursorStyle);

        form.section(I18n.t(S.setsec_ext_sec_tablet), card -> card
            .segmented(I18n.t(S.setsec_ext_tablet_mode_title), I18n.t(S.setsec_ext_tablet_mode_sub),
                tabletModeLabels, tabletModeSel, idx -> {
                    String nextMode = GraphicsTabletLogic.MODES[idx];
                    if (!nextMode.equals(curTabletMode)) {
                        PrefsStore.setExtTabletMode(act, nextMode);
                        ExternalDisplayController.getInstance().notifySettingsChanged();
                        host.render();
                    }
                })
            .toggle(I18n.t(S.setsec_ext_tablet_prop_title), I18n.t(S.setsec_ext_tablet_prop_sub),
                PrefsStore.isExtTabletForceProportions(act), on -> {
                    PrefsStore.setExtTabletForceProportions(act, on);
                    ExternalDisplayController.getInstance().notifySettingsChanged();
                })
            .segmented(I18n.t(S.setsec_ext_tablet_area_title), areaLabels, areaSel, idx -> {
                if (idx != areaSel) {
                    PrefsStore.setExtTabletAreaScale(act, GraphicsTabletLogic.AREA_SCALE_PRESETS[idx]);
                    ExternalDisplayController.getInstance().notifySettingsChanged();
                    host.render();
                }
            })
            .segmented(I18n.t(S.setsec_ext_tablet_cursor_title), cursorLabels, cursorSel, idx -> {
                String nextStyle = GraphicsTabletLogic.CURSOR_STYLES[idx];
                if (!nextStyle.equals(curCursorStyle)) {
                    PrefsStore.setExtTabletCursorStyle(act, nextStyle);
                    WaylandServer.setTabletCursorMode(GraphicsTabletLogic.cursorStyleToNativeInt(nextStyle));
                    ExternalDisplayController.getInstance().notifySettingsChanged();
                    host.render();
                }
            })
            .toggle(I18n.t(S.setsec_ext_tablet_hide_dock_title), I18n.t(S.setsec_ext_tablet_hide_dock_sub),
                PrefsStore.isExtTabletHideDockInPenOnly(act), on -> {
                    PrefsStore.setExtTabletHideDockInPenOnly(act, on);
                    ExternalDisplayController.getInstance().notifySettingsChanged();
                })
            .toggle(I18n.t(S.setsec_ext_tablet_left_handed_title), I18n.t(S.setsec_ext_tablet_left_handed_sub),
                PrefsStore.isExtTabletLeftHanded(act), on -> {
                    PrefsStore.setExtTabletLeftHanded(act, on);
                    ExternalDisplayController.getInstance().notifySettingsChanged();
                }));

        /* Resolution & Scaling Presets */
        List<FormBuilder.RadioOption> resOpts = Arrays.asList(
            FormBuilder.RadioOption.of(PrefsStore.EXT_RES_AUTO,
                I18n.t(S.setsec_ext_res_auto_title), I18n.t(S.setsec_ext_res_auto_sub)),
            FormBuilder.RadioOption.of(PrefsStore.EXT_RES_NATIVE_1X,
                I18n.t(S.setsec_ext_res_native_1x_title), I18n.t(S.setsec_ext_res_native_1x_sub)),
            FormBuilder.RadioOption.of(PrefsStore.EXT_RES_NATIVE_2X,
                I18n.t(S.setsec_ext_res_native_2x_title), I18n.t(S.setsec_ext_res_native_2x_sub)),
            FormBuilder.RadioOption.of(PrefsStore.EXT_RES_1080P_FIT,
                I18n.t(S.setsec_ext_res_1080p_title), I18n.t(S.setsec_ext_res_1080p_sub)),
            FormBuilder.RadioOption.of(PrefsStore.EXT_RES_720P_FIT,
                I18n.t(S.setsec_ext_res_720p_title), I18n.t(S.setsec_ext_res_720p_sub))
        );
        form.radioSection(I18n.t(S.setsec_ext_sec_res), resOpts, PrefsStore.getExtResolution(act), key -> {
            PrefsStore.setExtResolution(act, key);
            ExternalDisplayController.getInstance().onDisplaySettingsChanged();
            host.render();
        });

        form.footer(I18n.t(S.setsec_ext_footer));
    }

    /* ======================== FILE DIALOGS ======================== */

    private void renderFileDialog(FormBuilder form) {
        Activity act = host.activity();
        host.page().setTitle(I18n.t(S.main_set_file_dialog));
        host.page().setSubtitle(I18n.t(S.setsec_file_dialog_sub));

        List<FormBuilder.RadioOption> opts = Arrays.asList(
            FormBuilder.RadioOption.of(PrefsStore.FILE_DIALOG_LINUX,
                I18n.t(S.setsec_file_dialog_linux_title), I18n.t(S.setsec_file_dialog_linux_sub)),
            FormBuilder.RadioOption.of(PrefsStore.FILE_DIALOG_ANDROID,
                I18n.t(S.setsec_file_dialog_android_title), I18n.t(S.setsec_file_dialog_android_sub))
        );
        form.radioCard(6, opts, PrefsStore.getFileDialogMode(act), key -> {
            PrefsStore.setFileDialogMode(act, key);
            PortalBridge.syncFileChooserPolicy(act);
            host.render();
        }).footer(I18n.t(S.setsec_file_dialog_footer));
    }

    /* ======================== PERFORMANCE HUD ======================== */

    private void renderHud(FormBuilder form) {
        Activity act = host.activity();
        UiKit.Palette p = host.palette();
        host.page().setTitle(I18n.t(S.main_set_hud));
        host.page().setSubtitle(I18n.t(S.setsec_hud_sub));

        /* 1. Render & FPS */
        String curPos = PrefsStore.getHudPosition(act);
        form.section(I18n.t(S.setsec_hud_sec_render), card -> card
            .toggle(
                I18n.t(S.setsec_hud_enable_title), I18n.t(S.setsec_hud_enable_sub),
                PrefsStore.isHudEnabled(act), on -> {
                    PrefsStore.setHudEnabled(act, on);
                    WaylandServer.refreshDisplaySettings();
                    host.render();
                })
            .nav(
                I18n.t(S.setsec_hud_sec_pos), null,
                PrefsStore.hudPositionLabel(curPos),
                () -> {
                    List<SelectionDialog.Option> posOpts = Arrays.asList(
                        SelectionDialog.Option.of(HudLogic.POS_TOP_END,
                            I18n.t(S.distro_hud_pos_top_end), I18n.t(S.setsec_hud_pos_top_end_sub)),
                        SelectionDialog.Option.of(HudLogic.POS_TOP_START,
                            I18n.t(S.distro_hud_pos_top_start), I18n.t(S.setsec_hud_pos_top_start_sub))
                    );
                    SelectionDialog.showSingleChoice(
                        act, p, I18n.t(S.setsec_hud_sec_pos), null, posOpts, curPos, opt -> {
                            PrefsStore.setHudPosition(act, opt.key);
                            WaylandServer.refreshDisplaySettings();
                            host.render();
                        });
                }));

        /* 2. Input Method (IME) */
        int curApiSim = PrefsStore.getDebugImeApiSim(act);
        form.section(I18n.t(S.setsec_hud_sec_ime), card -> card
            .toggle(
                I18n.t(S.setsec_hud_ime_state_title), I18n.t(S.setsec_hud_ime_state_sub),
                BuildFlags.DEBUG && PrefsStore.isDebugImeHudEnabled(act), on -> {
                    if (!BuildFlags.DEBUG) {
                        Toast.makeText(act, I18n.t(S.setsec_hud_debug_only_toast), Toast.LENGTH_SHORT).show();
                        host.render();
                        return;
                    }
                    PrefsStore.setDebugImeHudEnabled(act, on);
                    WaylandServer.refreshDisplaySettings();
                    host.render();
                })
            .toggle(
                I18n.t(S.setsec_hud_ime_android_title), I18n.t(S.setsec_hud_ime_android_sub),
                BuildFlags.DEBUG && PrefsStore.isDebugImeAndroidEnabled(act), on -> {
                    if (!BuildFlags.DEBUG) {
                        Toast.makeText(act, I18n.t(S.setsec_hud_debug_only_toast), Toast.LENGTH_SHORT).show();
                        host.render();
                        return;
                    }
                    PrefsStore.setDebugImeAndroidEnabled(act, on);
                    WaylandServer.refreshDisplaySettings();
                    host.render();
                })
            .toggle(
                I18n.t(S.setsec_hud_ime_buffer_title), I18n.t(S.setsec_hud_ime_buffer_sub),
                BuildFlags.DEBUG && PrefsStore.isDebugImeBufferEnabled(act), on -> {
                    if (!BuildFlags.DEBUG) {
                        Toast.makeText(act, I18n.t(S.setsec_hud_debug_only_toast), Toast.LENGTH_SHORT).show();
                        host.render();
                        return;
                    }
                    PrefsStore.setDebugImeBufferEnabled(act, on);
                    WaylandServer.refreshDisplaySettings();
                    host.render();
                })
            .toggle(
                I18n.t(S.setsec_hud_ime_events_title), I18n.t(S.setsec_hud_ime_events_sub),
                BuildFlags.DEBUG && PrefsStore.isDebugImeEventsEnabled(act), on -> {
                    if (!BuildFlags.DEBUG) {
                        Toast.makeText(act, I18n.t(S.setsec_hud_debug_only_toast), Toast.LENGTH_SHORT).show();
                        host.render();
                        return;
                    }
                    PrefsStore.setDebugImeEventsEnabled(act, on);
                    WaylandServer.refreshDisplaySettings();
                    host.render();
                })
            .toggle(
                I18n.t(S.setsec_hud_ime_overlay_title), I18n.t(S.setsec_hud_ime_overlay_sub),
                BuildFlags.DEBUG && PrefsStore.isDebugImeOverlayEnabled(act), on -> {
                    if (!BuildFlags.DEBUG) {
                        Toast.makeText(act, I18n.t(S.setsec_hud_debug_only_toast), Toast.LENGTH_SHORT).show();
                        host.render();
                        return;
                    }
                    PrefsStore.setDebugImeOverlayEnabled(act, on);
                    WaylandServer.refreshDisplaySettings();
                    host.render();
                })
            .nav(
                I18n.t(S.setsec_hud_ime_api_sim_title), I18n.t(S.setsec_hud_ime_api_sim_sub),
                PrefsStore.debugImeApiSimLabel(curApiSim),
                () -> {
                    if (!BuildFlags.DEBUG) {
                        Toast.makeText(act, I18n.t(S.setsec_hud_debug_only_toast), Toast.LENGTH_SHORT).show();
                        return;
                    }
                    List<SelectionDialog.Option> apiOpts = Arrays.asList(
                        SelectionDialog.Option.of(
                            Integer.toString(ImePolicyLogic.DEBUG_IME_API_NATIVE),
                            I18n.t(S.setsec_hud_ime_api_native, android.os.Build.VERSION.SDK_INT),
                            I18n.t(S.setsec_hud_ime_api_native_sub)),
                        SelectionDialog.Option.of(
                            Integer.toString(ImePolicyLogic.DEBUG_IME_API_29),
                            I18n.t(S.setsec_hud_ime_api_29),
                            I18n.t(S.setsec_hud_ime_api_29_sub)),
                        SelectionDialog.Option.of(
                            Integer.toString(ImePolicyLogic.DEBUG_IME_API_30),
                            I18n.t(S.setsec_hud_ime_api_30),
                            I18n.t(S.setsec_hud_ime_api_30_sub)),
                        SelectionDialog.Option.of(
                            Integer.toString(ImePolicyLogic.DEBUG_IME_API_32),
                            I18n.t(S.setsec_hud_ime_api_32),
                            I18n.t(S.setsec_hud_ime_api_32_sub))
                    );
                    SelectionDialog.showSingleChoice(
                        act, p, I18n.t(S.setsec_hud_ime_api_sim_title),
                        I18n.t(S.setsec_hud_ime_api_sim_sub),
                        apiOpts, Integer.toString(curApiSim), opt -> {
                            int v = ImePolicyLogic.DEBUG_IME_API_NATIVE;
                            try { v = Integer.parseInt(opt.key); } catch (NumberFormatException ignored) {}
                            PrefsStore.setDebugImeApiSim(act, v);
                            WaylandServer.refreshDisplaySettings();
                            host.render();
                        });
                }));
    }

    /* ======================== AQUICAST ======================== */

    private void renderAquicast(FormBuilder form) {
        Activity act = host.activity();
        UiKit.Palette p = host.palette();
        host.page().setTitle(I18n.t(S.main_set_aquicast));
        host.page().setSubtitle(I18n.t(S.setsec_cast_sub));

        boolean running = CastServer.isRunning();
        form.card(6, card -> card.toggle(
            I18n.t(S.setsec_cast_enable_title), I18n.t(S.setsec_cast_enable_sub),
            running, on -> {
                if (on) {
                    if (!WaylandServer.isRunning()) {
                        Toast.makeText(act, I18n.t(S.setsec_cast_need_instance), Toast.LENGTH_LONG).show();
                        host.render();
                        return;
                    }
                    LinuxService.startCast(act);
                } else {
                    LinuxService.stopCast(act);
                }
            }));

        if (running) {
            int port = CastServer.activePort();
            int clientCount = CastServer.connectedClientCount();
            boolean connected = clientCount > 0;
            String url = CastServer.launchUrl();
            String lanUrl = CastServer.lanLaunchUrl();
            String adbCmd = "adb forward tcp:" + port + " tcp:" + port;

            form.surfaceCard(10, card -> {
                LinearLayout head = new LinearLayout(act);
                head.setOrientation(LinearLayout.HORIZONTAL);
                head.setGravity(Gravity.CENTER_VERTICAL);
                head.addView(UiKit.text(act, I18n.t(S.setsec_cast_status_title), 14.5f, p.textPrimary, UiKit.SANS_BOLD),
                    new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                String pillLabel = clientCount > 1
                    ? I18n.t(S.setsec_cast_state_connected_multi, clientCount)
                    : (connected
                        ? I18n.t(S.setsec_cast_state_connected)
                        : I18n.t(S.setsec_cast_state_listening, port));
                head.addView(UiKit.pill(act, pillLabel,
                    connected ? p.greenPill : p.accentSoft,
                    connected ? p.greenPillText : p.accentText,
                    0, 24, 11.5f, 999f));
                card.addView(head);

                TextView sumTv = UiKit.text(act, CastServer.statusSummary(), 13f, p.textSecondary, UiKit.SANS);
                sumTv.setPadding(0, host.dpPx(6), 0, 0);
                card.addView(sumTv);

                if (lanUrl != null) {
                    TextView lanTv = UiKit.text(act, I18n.t(S.setsec_cast_lan_hint, lanUrl), 12f, p.accentText, Typeface.MONOSPACE);
                    lanTv.setPadding(0, host.dpPx(6), 0, 0);
                    lanTv.setClickable(true);
                    lanTv.setOnClickListener(v -> copyText(act, "Aquicast LAN URL", lanUrl, I18n.t(S.setsec_cast_copied_lan_url)));
                    card.addView(lanTv);
                }

                TextView adbTv = UiKit.text(act, I18n.t(S.setsec_cast_adb_hint, adbCmd), 12f, p.textSecondary, Typeface.MONOSPACE);
                adbTv.setPadding(0, host.dpPx(6), 0, 0);
                adbTv.setClickable(true);
                adbTv.setOnClickListener(v -> copyText(act, "Aquicast ADB", adbCmd, I18n.t(S.setsec_cast_copied_cmd)));
                card.addView(adbTv);

                LinearLayout btns = UiKit.buttonRow(act);
                LinearLayout copyBtn = UiKit.tonalButton(act, I18n.t(S.setsec_cast_btn_copy_url),
                    R.drawable.ic_copy, p.surfaceMuted, p.textPrimary, p.surfacePressed);
                copyBtn.setOnClickListener(v -> copyText(act, "Aquicast URL", url, I18n.t(S.setsec_cast_copied_url)));
                btns.addView(copyBtn);

                LinearLayout openBtn = UiKit.tonalButton(act, I18n.t(S.setsec_cast_btn_open_browser),
                    R.drawable.ic_display, p.accentSoft, p.accentText, p.accentPressed);
                openBtn.setOnClickListener(v -> openCastInBrowser(act, url));
                btns.addView(openBtn, UiKit.lpWrap(act, 8, 0, 0, 0));
                card.addView(btns, UiKit.lpMatchWrap(act, 12, 0));

                if (lanUrl != null) {
                    LinearLayout lanBtns = UiKit.buttonRow(act);
                    LinearLayout copyLanBtn = UiKit.tonalButton(act, I18n.t(S.setsec_cast_btn_copy_lan_url),
                        R.drawable.ic_copy, p.accentSoft, p.accentText, p.accentPressed);
                    copyLanBtn.setOnClickListener(v -> copyText(act, "Aquicast LAN URL", lanUrl, I18n.t(S.setsec_cast_copied_lan_url)));
                    lanBtns.addView(copyLanBtn);
                    card.addView(lanBtns, UiKit.lpMatchWrap(act, 8, 0));
                }
            });
        }

        /* Slim 1-row Web Client status card routing to Components Hub */
        UpdateHubStore.HubSnapshot hubSnap = UpdateHubStore.getCachedSnapshot();
        ComponentHubLogic.ComponentStatus castSt = hubSnap != null
            ? hubSnap.byId(UpdateManifestLogic.ID_AQUICAST) : null;
        String webSub;
        String webVal;
        if (castSt == null || !castSt.installed) {
            webSub = I18n.t(S.setsec_cast_web_manage_missing_sub);
            webVal = I18n.t(S.setsec_cast_web_state_missing);
        } else if (castSt.state == ComponentHubLogic.InstallState.UPDATE_AVAILABLE) {
            String av = !castSt.availableVersion.isEmpty()
                ? ComponentsActivity.formatVerTag(castSt.availableVersion, UpdateManifestLogic.ID_AQUICAST)
                : I18n.t(S.common_update);
            webSub = I18n.t(S.setsec_cast_web_manage_upd_sub, av);
            webVal = I18n.t(S.setsec_cast_web_state_update);
        } else {
            String ver = "local".equalsIgnoreCase(castSt.installedVersion)
                ? I18n.t(S.setsec_cast_web_state_local)
                : (!castSt.installedVersion.isEmpty()
                    ? ComponentsActivity.formatVerTag(castSt.installedVersion, UpdateManifestLogic.ID_AQUICAST)
                    : I18n.t(S.main_installed));
            webSub = I18n.t(S.setsec_cast_web_manage_ok_sub, ver);
            webVal = ver;
        }
        form.section(I18n.t(S.setsec_cast_sec_web), card -> card
            .nav(I18n.t(S.setsec_cast_web_title), webSub, webVal,
                () -> act.startActivity(ComponentsActivity.intent(act))));

        List<FormBuilder.RadioOption> codecOpts = Arrays.asList(
            FormBuilder.RadioOption.of(CastProtocolLogic.CODEC_PREF_AUTO,
                I18n.t(S.setsec_cast_codec_auto_title), I18n.t(S.setsec_cast_codec_auto_sub)),
            FormBuilder.RadioOption.of(CastProtocolLogic.CODEC_PREF_H264,
                I18n.t(S.setsec_cast_codec_h264_title), I18n.t(S.setsec_cast_codec_h264_sub)),
            FormBuilder.RadioOption.of(CastProtocolLogic.CODEC_PREF_HEVC,
                I18n.t(S.setsec_cast_codec_hevc_title), I18n.t(S.setsec_cast_codec_hevc_sub))
        );
        form.radioSection(I18n.t(S.setsec_cast_sec_codec), codecOpts, PrefsStore.getCastCodec(act), key -> {
            PrefsStore.setCastCodec(act, key);
            CastServer.onSettingsChanged();
            host.render();
        });

        List<FormBuilder.RadioOption> resOpts = Arrays.asList(
            FormBuilder.RadioOption.of(CastAtlasLogic.RES_CAP_AUTO,
                I18n.t(S.setsec_cast_res_auto_title), I18n.t(S.setsec_cast_res_auto_sub)),
            FormBuilder.RadioOption.of(CastAtlasLogic.RES_CAP_4K,
                I18n.t(S.setsec_cast_res_4k_title), I18n.t(S.setsec_cast_res_4k_sub))
        );
        form.radioSection(I18n.t(S.setsec_cast_sec_res), resOpts, PrefsStore.getCastResCap(act), key -> {
            PrefsStore.setCastResCap(act, key);
            CastServer.onSettingsChanged();
            host.render();
        });

        form.section(I18n.t(S.setsec_cast_sec_security), card -> card
            .toggle(I18n.t(S.setsec_cast_lan_http_title), I18n.t(S.setsec_cast_lan_http_sub),
                PrefsStore.isCastAllowLanHttp(act), on -> {
                    PrefsStore.setCastAllowLanHttp(act, on);
                    if (CastServer.isRunning()) LinuxService.startCast(act);
                })
            .toggle(I18n.t(S.setsec_cast_lan_launcher_title), I18n.t(S.setsec_cast_lan_launcher_sub),
                PrefsStore.isCastAllowLanLauncher(act), on -> {
                    PrefsStore.setCastAllowLanLauncher(act, on);
                    CastServer.onSettingsChanged();
                })
            .toggle(I18n.t(S.setsec_cast_proxy_title), I18n.t(S.setsec_cast_proxy_sub),
                PrefsStore.isCastAllowRemoteProxy(act), on -> PrefsStore.setCastAllowRemoteProxy(act, on)));

        form.footer(I18n.t(S.setsec_cast_footer));
    }

    private static void copyText(Activity act, String label, String text, String toastMsg) {
        if (text == null || text.isEmpty()) return;
        ClipboardManager cm = (ClipboardManager) act.getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText(label, text));
            Toast.makeText(act, toastMsg, Toast.LENGTH_SHORT).show();
        }
    }

    private static void openCastInBrowser(Activity act, String url) {
        if (url == null || url.isEmpty()) return;
        try {
            Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            act.startActivity(i);
        } catch (Throwable e) {
            copyText(act, "Aquicast URL", url, I18n.t(S.setsec_cast_no_browser));
        }
    }

    private static int indexOf(String[] arr, String target) {
        for (int i = 0; i < arr.length; i++) {
            if (arr[i].equals(target)) return i;
        }
        return 0;
    }

    private static int nearestIndex(float[] arr, float target) {
        int best = 0;
        float bestDiff = Float.MAX_VALUE;
        for (int i = 0; i < arr.length; i++) {
            float d = Math.abs(target - arr[i]);
            if (d < bestDiff) {
                bestDiff = d;
                best = i;
            }
        }
        return best;
    }
}
