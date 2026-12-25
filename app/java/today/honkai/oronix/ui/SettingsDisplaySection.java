package today.honkai.oronix.ui;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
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
import today.honkai.oronix.I18n;
import today.honkai.oronix.LinuxService;
import today.honkai.oronix.R;
import today.honkai.oronix.S;
import today.honkai.oronix.WaylandServer;
import today.honkai.oronix.core.PrefsStore;
import today.honkai.oronix.desktop.DesktopHostActivity;
import today.honkai.oronix.desktop.DesktopPluginLogic;
import today.honkai.oronix.desktop.DesktopPluginManager;
import today.honkai.oronix.desktop.DesktopPluginVerifier;
import today.honkai.oronix.desktop.spi.DesktopSpiVersion;
import today.honkai.oronix.display.ExternalDisplayController;
import today.honkai.oronix.display.ExternalDisplayLogic;
import today.honkai.oronix.display.HudLogic;
import today.honkai.oronix.display.ViewportLayoutLogic;
import today.honkai.oronix.distro.InstanceStore;
import today.honkai.oronix.input.GraphicsTabletLogic;
import today.honkai.oronix.platform.CastAtlasLogic;
import today.honkai.oronix.platform.CastProtocolLogic;
import today.honkai.oronix.platform.CastServer;
import today.honkai.oronix.platform.CastWebLogic;
import today.honkai.oronix.platform.CastWebStore;
import today.honkai.oronix.portal.PortalBridge;

/**
 * Display-related settings sections: Status Bar, Display Cutout, External Display, and Performance HUD.
 */
final class SettingsDisplaySection implements SettingsSectionActivity.SectionController {
    private final SettingsSectionActivity.Host host;

    private TextView cutoutDetectTv;
    private String cutoutDraft = "";
    private CastWebLogic.InstalledWebMeta cachedCastWebMeta;
    private boolean castWebMetaLoaded;
    private boolean castWebMetaLoading;
    private DesktopPluginVerifier.VerificationResult cachedDesktopProbe;
    private String cachedDesktopVersionName = "";
    private boolean desktopProbeLoaded;
    private boolean desktopProbeLoading;

    private final ExternalDisplayController.ExternalDisplayListener extDisplayListener = this::onExternalDisplayChanged;
    private final Runnable castStatusListener = this::onExternalDisplayChanged;
    private final DesktopPluginManager.LifecycleListener desktopLifecycleListener =
        new DesktopPluginManager.LifecycleListener() {
            @Override
            public void onPluginUnloaded(long newSessionGen, boolean replacing, String reason) {
                if (host.isAlive()) {
                    desktopProbeLoaded = false;
                    refreshDesktopPluginProbeAsync();
                }
            }

            @Override
            public void onPluginReloaded(long newSessionGen, DesktopPluginManager.LoadedPlugin plugin) {
                if (host.isAlive()) {
                    desktopProbeLoaded = false;
                    refreshDesktopPluginProbeAsync();
                }
            }
        };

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
            DesktopPluginManager.addLifecycleListener(desktopLifecycleListener);
            desktopProbeLoaded = false;
            host.render();
            refreshDesktopPluginProbeAsync();
        } else if (SettingsSectionActivity.SECTION_AQUICAST.equals(section)) {
            CastServer.addStatusListener(castStatusListener);
            host.render();
            refreshCastWebMetaAsync();
        } else if (SettingsSectionActivity.SECTION_CUTOUT.equals(section)) {
            host.page().root.post(this::refreshCutoutHint);
        }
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
        DesktopPluginManager.removeLifecycleListener(desktopLifecycleListener);
    }

    @Override
    public void render(String section, FormBuilder form) {
        cutoutDetectTv = null;
        switch (section) {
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

        renderDesktopPluginSection(form);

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

        /* Physical Keyboard */
        List<FormBuilder.RadioOption> hwKbdOpts = Arrays.asList(
            FormBuilder.RadioOption.of(PrefsStore.EXT_HW_KBD_DIRECT,
                I18n.t(S.setsec_ext_hw_kbd_direct_title), I18n.t(S.setsec_ext_hw_kbd_direct_sub)),
            FormBuilder.RadioOption.of(PrefsStore.EXT_HW_KBD_ANDROID_IME,
                I18n.t(S.setsec_ext_hw_kbd_android_title), I18n.t(S.setsec_ext_hw_kbd_android_sub))
        );
        form.radioSection(I18n.t(S.setsec_ext_sec_hw_kbd), hwKbdOpts, PrefsStore.getExtHwKbdMode(act), key -> {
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

    private void renderDesktopPluginSection(FormBuilder form) {
        Activity act = host.activity();
        UiKit.Palette p = host.palette();
        if (!desktopProbeLoaded && !desktopProbeLoading) refreshDesktopPluginProbeAsync();
        DesktopPluginVerifier.VerificationResult vr = cachedDesktopProbe;
        boolean ready = vr != null && vr.isOk();
        boolean tripped = vr != null && vr.status == DesktopPluginLogic.DesktopPluginStatus.CIRCUIT_BREAKER_TRIPPED;

        String pillLabel;
        int pillBg = p.dangerSoft, pillFg = p.danger;
        String desc;
        if (!desktopProbeLoaded && vr == null) {
            pillLabel = I18n.t(S.setsec_desktop_pill_checking);
            pillBg = p.surfaceMuted; pillFg = p.textSecondary;
            desc = I18n.t(S.setsec_desktop_status_checking);
        } else if (vr == null || vr.status == DesktopPluginLogic.DesktopPluginStatus.NOT_INSTALLED) {
            pillLabel = I18n.t(S.setsec_desktop_pill_missing);
            pillBg = p.surfaceMuted; pillFg = p.textSecondary;
            desc = I18n.t(S.setsec_desktop_status_not_installed);
        } else if (ready) {
            pillLabel = I18n.t(S.setsec_desktop_pill_ready);
            pillBg = p.greenPill; pillFg = p.greenPillText;
            String ver = !cachedDesktopVersionName.isEmpty() ? cachedDesktopVersionName : ("v" + vr.versionCode);
            desc = I18n.t(S.setsec_desktop_status_ready, ver, vr.versionCode, vr.spiVersion);
        } else if (vr.status == DesktopPluginLogic.DesktopPluginStatus.SIGNATURE_MISMATCH) {
            pillLabel = I18n.t(S.setsec_desktop_pill_sig);
            desc = I18n.t(S.setsec_desktop_status_sig_mismatch);
        } else if (vr.status == DesktopPluginLogic.DesktopPluginStatus.SPI_INCOMPATIBLE) {
            pillLabel = I18n.t(S.setsec_desktop_pill_incompat);
            desc = I18n.t(S.setsec_desktop_status_spi_incompat, DesktopSpiVersion.SPI_VERSION);
        } else if (tripped) {
            pillLabel = I18n.t(S.setsec_desktop_pill_tripped);
            desc = I18n.t(S.setsec_desktop_status_tripped, !vr.detail.isEmpty() ? vr.detail : DesktopPluginLogic.ERR_CRASH);
        } else if (vr.status == DesktopPluginLogic.DesktopPluginStatus.DISABLED) {
            pillLabel = I18n.t(S.setsec_desktop_pill_disabled);
            pillBg = p.surfaceMuted; pillFg = p.textSecondary;
            desc = I18n.t(S.setsec_desktop_status_disabled);
        } else {
            pillLabel = I18n.t(S.setsec_desktop_pill_rejected);
            desc = I18n.t(S.setsec_desktop_status_rejected, vr.status.name() + (!vr.detail.isEmpty() ? (": " + vr.detail) : ""));
        }

        final String fPill = pillLabel, fDesc = desc;
        final int fBg = pillBg, fFg = pillFg;
        form.header(I18n.t(S.setsec_desktop_sec_title))
            .surfaceCard(0, card -> {
                LinearLayout head = new LinearLayout(act);
                head.setOrientation(LinearLayout.HORIZONTAL);
                head.setGravity(Gravity.CENTER_VERTICAL);
                head.addView(UiKit.text(act, I18n.t(S.setsec_desktop_plugin_title), 14.5f, p.textPrimary, UiKit.SANS_BOLD),
                    new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                head.addView(UiKit.pill(act, fPill, fBg, fFg, 0, 24, 11.5f, 999f));
                card.addView(head);
                TextView subTv = UiKit.text(act, fDesc, 13f, p.textSecondary, UiKit.SANS);
                subTv.setPadding(0, host.dpPx(6), 0, 0);
                card.addView(subTv);
                if (ready || tripped) {
                    LinearLayout btns = UiKit.buttonRow(act);
                    if (ready) {
                        LinearLayout openBtn = UiKit.tonalButton(act, I18n.t(S.setsec_desktop_btn_open),
                            R.drawable.ic_display, p.accentSoft, p.accentText, p.accentPressed);
                        openBtn.setOnClickListener(v -> {
                            if (!WaylandServer.isRunning()) {
                                Toast.makeText(act, I18n.t(S.setsec_desktop_need_instance), Toast.LENGTH_LONG).show();
                                return;
                            }
                            act.startActivity(DesktopHostActivity.buildIntent(act));
                        });
                        btns.addView(openBtn);
                    }
                    if (tripped) {
                        LinearLayout resetBtn = UiKit.tonalButton(act, I18n.t(S.setsec_desktop_btn_reset_breaker),
                            R.drawable.ic_refresh, p.dangerSoft, p.danger, p.surfacePressed);
                        resetBtn.setOnClickListener(v -> {
                            DesktopPluginManager.resetCircuitBreaker(act);
                            Toast.makeText(act, I18n.t(S.setsec_desktop_breaker_reset), Toast.LENGTH_SHORT).show();
                            desktopProbeLoaded = false;
                            refreshDesktopPluginProbeAsync();
                            host.render();
                        });
                        btns.addView(resetBtn, UiKit.lpWrap(act, ready ? 8 : 0, 0, 0, 0));
                    }
                    card.addView(btns, UiKit.lpMatchWrap(act, 12, 0));
                }
            })
            .card(8, card -> card.toggle(
                I18n.t(S.setsec_desktop_enable_title), I18n.t(S.setsec_desktop_enable_sub),
                ready && PrefsStore.isDesktopModeEnabled(act), on -> {
                    if (on && !ready) {
                        PrefsStore.setDesktopModeEnabled(act, false);
                        Toast.makeText(act, I18n.t(S.setsec_desktop_enable_need_ready), Toast.LENGTH_SHORT).show();
                    } else {
                        PrefsStore.setDesktopModeEnabled(act, on);
                    }
                    host.render();
                }));
    }

    private void refreshDesktopPluginProbeAsync() {
        if (desktopProbeLoading || !host.isAlive()) return;
        Activity act = host.activity();
        Context app = act.getApplicationContext();
        desktopProbeLoading = true;
        AsyncActionRunner.runAsync(act,
            () -> {
                DesktopPluginVerifier.VerificationResult vr = DesktopPluginManager.probeStatus(app);
                String verName = "";
                if (vr != null && vr.status != DesktopPluginLogic.DesktopPluginStatus.NOT_INSTALLED) {
                    try {
                        PackageManager pm = app.getPackageManager();
                        PackageInfo pi = pm != null ? pm.getPackageInfo(DesktopSpiVersion.PLUGIN_PACKAGE, 0) : null;
                        if (pi != null && pi.versionName != null) verName = pi.versionName;
                    } catch (Throwable ignored) {}
                }
                return new Object[]{ vr, verName };
            },
            pair -> {
                desktopProbeLoading = false;
                cachedDesktopProbe = (DesktopPluginVerifier.VerificationResult) pair[0];
                cachedDesktopVersionName = (String) pair[1];
                desktopProbeLoaded = true;
                if (host.isAlive()) host.render();
            },
            err -> {
                desktopProbeLoading = false;
                desktopProbeLoaded = true;
                if (host.isAlive()) host.render();
            });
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
        host.page().setTitle(I18n.t(S.main_set_hud));
        host.page().setSubtitle(I18n.t(S.setsec_hud_sub));

        form.card(6, card -> card.toggle(
            I18n.t(S.setsec_hud_enable_title), I18n.t(S.setsec_hud_enable_sub),
            PrefsStore.isHudEnabled(act), on -> {
                PrefsStore.setHudEnabled(act, on);
                WaylandServer.refreshDisplaySettings();
                host.render();
            }));

        List<FormBuilder.RadioOption> opts = Arrays.asList(
            FormBuilder.RadioOption.of(HudLogic.POS_TOP_END,
                I18n.t(S.distro_hud_pos_top_end), I18n.t(S.setsec_hud_pos_top_end_sub)),
            FormBuilder.RadioOption.of(HudLogic.POS_TOP_START,
                I18n.t(S.distro_hud_pos_top_start), I18n.t(S.setsec_hud_pos_top_start_sub))
        );
        form.radioSection(I18n.t(S.setsec_hud_sec_pos), opts, PrefsStore.getHudPosition(act), key -> {
            PrefsStore.setHudPosition(act, key);
            WaylandServer.refreshDisplaySettings();
            host.render();
        });
        form.footer(I18n.t(S.setsec_hud_footer));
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

        if (!castWebMetaLoaded && !castWebMetaLoading) {
            refreshCastWebMetaAsync();
        }
        CastWebLogic.InstalledWebMeta webMeta = cachedCastWebMeta;
        boolean webInstalled = webMeta != null;
        form.header(I18n.t(S.setsec_cast_sec_web))
            .surfaceCard(0, card -> {
                LinearLayout head = new LinearLayout(act);
                head.setOrientation(LinearLayout.HORIZONTAL);
                head.setGravity(Gravity.CENTER_VERTICAL);
                head.addView(UiKit.text(act, I18n.t(S.setsec_cast_web_title), 14.5f, p.textPrimary, UiKit.SANS_BOLD),
                    new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                String webPillLabel;
                if (!webInstalled) {
                    webPillLabel = I18n.t(S.setsec_cast_web_state_missing);
                } else if ("local".equalsIgnoreCase(webMeta.version)) {
                    webPillLabel = I18n.t(S.setsec_cast_web_state_local);
                } else {
                    webPillLabel = webMeta.version.startsWith("v") ? webMeta.version : ("v" + webMeta.version);
                }
                head.addView(UiKit.pill(act, webPillLabel,
                    webInstalled ? p.greenPill : p.surfaceMuted,
                    webInstalled ? p.greenPillText : p.textSecondary,
                    0, 24, 11.5f, 999f));
                card.addView(head);

                String webSub;
                if (!webInstalled) {
                    webSub = I18n.t(S.setsec_cast_web_missing_sub);
                } else if (!webMeta.sha256.isEmpty()) {
                    String shaShort = webMeta.sha256.length() > 12
                        ? (webMeta.sha256.substring(0, 12) + "\u2026") : webMeta.sha256;
                    webSub = I18n.t(S.setsec_cast_web_installed_sub, InstanceStore.formatBytes(webMeta.size), shaShort);
                } else {
                    webSub = I18n.t(S.setsec_cast_web_local_sub, InstanceStore.formatBytes(webMeta.size));
                }
                TextView subTv = UiKit.text(act, webSub, 13f, p.textSecondary, UiKit.SANS);
                subTv.setPadding(0, host.dpPx(6), 0, 0);
                card.addView(subTv);

                LinearLayout btns = UiKit.buttonRow(act);
                LinearLayout dlBtn = UiKit.tonalButton(act,
                    I18n.t(webInstalled ? S.setsec_cast_web_btn_update : S.setsec_cast_web_btn_download),
                    webInstalled ? R.drawable.ic_refresh : R.drawable.ic_download,
                    p.accentSoft, p.accentText, p.accentPressed);
                dlBtn.setOnClickListener(v -> downloadCastWebClient());
                btns.addView(dlBtn);

                if (webInstalled) {
                    LinearLayout rmBtn = UiKit.tonalButton(act, I18n.t(S.setsec_cast_web_btn_remove),
                        R.drawable.ic_close, p.dangerSoft, p.danger, p.surfacePressed);
                    rmBtn.setOnClickListener(v -> removeCastWebClient());
                    btns.addView(rmBtn, UiKit.lpWrap(act, 8, 0, 0, 0));
                }
                card.addView(btns, UiKit.lpMatchWrap(act, 12, 0));
            });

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

    private void refreshCastWebMetaAsync() {
        if (castWebMetaLoading || !host.isAlive()) return;
        Activity act = host.activity();
        Context app = act.getApplicationContext();
        castWebMetaLoading = true;
        AsyncActionRunner.runAsync(act,
            () -> CastWebStore.readInstalledMeta(app),
            meta -> {
                castWebMetaLoading = false;
                cachedCastWebMeta = meta;
                castWebMetaLoaded = true;
                if (host.isAlive()) host.render();
            },
            err -> {
                castWebMetaLoading = false;
                castWebMetaLoaded = true;
                if (host.isAlive()) host.render();
            });
    }

    private void downloadCastWebClient() {
        Activity act = host.activity();
        UiKit.Palette p = host.palette();
        Context app = act.getApplicationContext();
        AsyncActionRunner.runWithProgress(act, p, I18n.t(S.setsec_cast_web_dl_title),
            I18n.t(S.setsec_cast_web_stage_manifest), true, I18n.t(S.setsec_op_failed),
            (cancel, progress) -> CastWebStore.downloadOrUpdateWithStatus(app, cancel, progress),
            res -> {
                CastWebLogic.InstalledWebMeta meta = res != null ? res.meta : null;
                cachedCastWebMeta = meta;
                castWebMetaLoaded = true;
                String ver = meta != null && !meta.version.isEmpty()
                    ? (meta.version.startsWith("v") ? meta.version : ("v" + meta.version)) : "v1";
                int toastKey = (res == null || res.updated) ? S.setsec_cast_web_dl_ok : S.setsec_cast_web_up_to_date;
                Toast.makeText(act, I18n.t(toastKey, ver), Toast.LENGTH_SHORT).show();
                host.render();
            },
            null,
            err -> {
                String msg = (err != null && err.getMessage() != null && !err.getMessage().isEmpty())
                    ? err.getMessage() : I18n.t(S.setsec_op_failed);
                Toast.makeText(act, I18n.t(S.setsec_cast_web_dl_fail, msg), Toast.LENGTH_LONG).show();
                castWebMetaLoaded = false;
                refreshCastWebMetaAsync();
                host.render();
            });
    }

    private void removeCastWebClient() {
        Activity act = host.activity();
        Context app = act.getApplicationContext();
        AsyncActionRunner.runAsync(act,
            () -> {
                CastWebStore.removeInstalled(app);
                return Boolean.TRUE;
            },
            ok -> {
                cachedCastWebMeta = null;
                castWebMetaLoaded = true;
                Toast.makeText(act, I18n.t(S.setsec_cast_web_removed), Toast.LENGTH_SHORT).show();
                host.render();
            },
            err -> {
                castWebMetaLoaded = false;
                refreshCastWebMetaAsync();
                host.render();
            });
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
