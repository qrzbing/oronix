package today.honkai.oronix;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Color;
import android.hardware.input.InputManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;
import java.io.File;
import java.util.List;

/** Unified secondary page for lightweight global settings, bind mounts, and storage management. */
public final class SettingsSectionActivity extends Activity {
    static final String EXTRA_SECTION = "section";
    static final String EXTRA_INSTANCE_ID = "instance_id";

    static final String SECTION_APP_LANG = "app_lang";
    static final String SECTION_STATUS_BAR = "status_bar";
    static final String SECTION_CUTOUT = "cutout";
    static final String SECTION_IME_MODE = "ime_mode";
    static final String SECTION_BACK_MODE = "back_mode";
    static final String SECTION_INPUT_CONTROLS = "input_controls";
    static final String SECTION_GAMEPAD = "gamepad";
    static final String SECTION_EXT_DISPLAY = "ext_display";
    static final String SECTION_AUDIO_OUTPUT = "audio_output";
    static final String SECTION_NETWORK = "network";
    static final String SECTION_LANG = "lang";
    static final String SECTION_BINDS = "binds";
    static final String SECTION_VK_ICD = "vk_icd";
    static final String SECTION_HUD = "hud";
    static final String SECTION_STORAGE = "storage";
    static final String SECTION_RELIABILITY = "reliability";
    static final String SECTION_ABOUT = "about";
    static final String SECTION_SPONSOR = "sponsor";

    private static final String URL_TELEGRAM = "https://t.me/oro_nix";
    private static final String URL_GITHUB = "https://github.com/qrzbing/oronix";
    private static final String URL_AFDIAN = "https://afdian.com/a/qrzbing";
    private static final String URL_ALIPAY_QR = "https://qr.alipay.com/fkx18110zkzbgh6rypcmw45";

    private static final int REQ_STORAGE = 310;
    private static final long AUDIO_POLL_INTERVAL_MS = 1500L;

    static Intent intent(Context ctx, String section) {
        Intent i = new Intent(ctx, SettingsSectionActivity.class);
        i.putExtra(EXTRA_SECTION, section);
        return i;
    }

    static Intent intentForInstance(Context ctx, String section, String instanceId) {
        Intent i = intent(ctx, section);
        if (instanceId != null && !instanceId.isEmpty()) i.putExtra(EXTRA_INSTANCE_ID, instanceId);
        return i;
    }

    static String extResolutionShortLabel(String mode) {
        switch (Distro.normalizeExtResolution(mode)) {
            case Distro.EXT_RES_NATIVE_1X: return I18n.t(S.setsec_ext_res_native_1x_short);
            case Distro.EXT_RES_NATIVE_2X: return I18n.t(S.setsec_ext_res_native_2x_short);
            case Distro.EXT_RES_1080P_FIT: return I18n.t(S.setsec_ext_res_1080p_short);
            case Distro.EXT_RES_720P_FIT:  return I18n.t(S.setsec_ext_res_720p_short);
            case Distro.EXT_RES_AUTO:
            default:                       return I18n.t(S.setsec_ext_res_auto_short);
        }
    }

    private UiKit.Palette p;
    private int i18nVer;
    private UiKit.SubPage page;
    private String section = SECTION_STATUS_BAR;
    private String instanceId;

    /* Per-section UI state kept across re-renders so user drafts are never lost */
    private TextView cutoutDetectTv;
    private String cutoutDraft = "";
    private boolean proxyCustomMode;
    private String proxyDraft = "";
    private String mirrorModeDraft = GithubMirrorPolicy.GH_MIRROR_MODE_AUTO;
    private String mirrorDraft = "";
    private boolean langCustomMode;
    private String langDraft = "";
    private boolean vkCustomMode;
    private String vkDraft = "";
    private boolean bindsRawMode;
    private String bindsRawDraft = "";
    private String bindHostDraft = "";
    private String bindGuestDraft = "";
    private boolean pendingStorageCheck;
    private boolean lastStorageGranted;
    private boolean calculatingNix;
    private UiKit.ProgressDialog activeProgress;
    private final Handler uiHandler = new Handler(Looper.getMainLooper());
    private boolean audioPollActive;
    private String lastAudioRenderSig;
    private String lastExtAudioSummary;
    private final Runnable audioPollTick = new Runnable() {
        @Override public void run() {
            if (!audioPollActive || isFinishing() || isDestroyed() || !SECTION_AUDIO_OUTPUT.equals(section)) {
                audioPollActive = false;
                return;
            }
            AudioOutputController.getInstance().refreshNow(SettingsSectionActivity.this);
            if (audioPollActive && !isFinishing() && !isDestroyed()) {
                uiHandler.postDelayed(this, AUDIO_POLL_INTERVAL_MS);
            }
        }
    };
    private final ExternalDisplayController.ExternalDisplayListener extDisplayListener = () -> {
        if (!isFinishing() && !isDestroyed() && SECTION_EXT_DISPLAY.equals(section)) render();
    };
    private final AudioOutputController.AudioOutputListener audioOutputListener = this::renderAudioSectionIfChanged;
    private boolean gamepadListenerRegistered;
    private final InputManager.InputDeviceListener gamepadInputListener = new InputManager.InputDeviceListener() {
        @Override public void onInputDeviceAdded(int deviceId) { refreshGamepadSection(); }
        @Override public void onInputDeviceRemoved(int deviceId) { refreshGamepadSection(); }
        @Override public void onInputDeviceChanged(int deviceId) { refreshGamepadSection(); }
    };
    private final Runnable gamepadServerListener = this::refreshGamepadSection;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        p = UiKit.applyThemeAndBars(this);
        i18nVer = I18n.version();

        Intent in = getIntent();
        String s = in != null ? in.getStringExtra(EXTRA_SECTION) : null;
        section = (s != null && !s.isEmpty()) ? s : SECTION_STATUS_BAR;
        instanceId = in != null ? in.getStringExtra(EXTRA_INSTANCE_ID) : null;
        if (instanceId != null && !instanceId.isEmpty() && InstanceStore.find(this, instanceId) == null) {
            Toast.makeText(this, I18n.t(S.common_instance_not_found), Toast.LENGTH_SHORT).show();
            finish();
            return;
        }

        initDrafts();
        lastStorageGranted = Distro.hasAllFilesAccess(this);
        if (SECTION_AUDIO_OUTPUT.equals(section)) {
            AudioOutputController.getInstance().refreshNow(this);
        }

        page = UiKit.subPageScaffold(this, p, "", "", false);
        render();
        if (SECTION_CUTOUT.equals(section)) {
            page.root.post(this::refreshCutoutHint);
        }
    }

    private void initDrafts() {
        int cut = Distro.getCutoutMaxDp(this);
        if (cut > 0 && cut != 36 && cut != 48 && cut != 64) {
            cutoutDraft = Integer.toString(cut);
        }
        String proxy = Distro.getProxy(this);
        proxyCustomMode = !proxy.isEmpty();
        proxyDraft = proxy;
        mirrorModeDraft = Distro.getGithubMirrorMode(this);
        mirrorDraft = Distro.getGithubCustomMirror(this);

        String lang = Distro.getLang(this);
        langCustomMode = !lang.isEmpty() && !"zh_CN.UTF-8".equals(lang)
            && !DesktopLogic.DEFAULT_LANG.equals(lang) && !DesktopLogic.FALLBACK_LANG.equals(lang);
        langDraft = lang;

        String vk = Distro.getVkIcd(this);
        vkCustomMode = !vk.isEmpty();
        vkDraft = vk;
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (UiKit.isDark(this) != p.dark || I18n.version() != i18nVer) {
            recreate();
            return;
        }
        WaylandServer.setForeground(this, true);
        if (pendingStorageCheck) {
            pendingStorageCheck = false;
            if (Distro.hasAllFilesAccess(this)) {
                String msg = LinuxService.runningCount() > 0
                    ? I18n.t(S.main_storage_granted_restart)
                    : I18n.t(S.main_storage_granted);
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
            }
        }
        boolean grantedNow = Distro.hasAllFilesAccess(this);
        if (SECTION_BINDS.equals(section) && grantedNow != lastStorageGranted) {
            lastStorageGranted = grantedNow;
            render();
        } else if (SECTION_STORAGE.equals(section) || SECTION_RELIABILITY.equals(section)) {
            render();
        } else if (SECTION_EXT_DISPLAY.equals(section)) {
            ExternalDisplayController.getInstance().ensureMonitoring(this);
            ExternalDisplayController.getInstance().addListener(extDisplayListener);
            AudioOutputController.getInstance().addListener(this, audioOutputListener);
            render();
        } else if (SECTION_AUDIO_OUTPUT.equals(section)) {
            AudioOutputController.getInstance().addListener(this, audioOutputListener);
            startAudioPoll();
            renderAudioSectionIfChanged();
        } else if (SECTION_GAMEPAD.equals(section)) {
            registerGamepadListeners();
            render();
        } else if (SECTION_CUTOUT.equals(section)) {
            page.root.post(this::refreshCutoutHint);
        }
    }

    @Override
    protected void onPause() {
        stopAudioPoll();
        unregisterGamepadListeners();
        AudioOutputController.getInstance().removeListener(audioOutputListener);
        ExternalDisplayController.getInstance().removeListener(extDisplayListener);
        WaylandServer.setForeground(this, false);
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        stopAudioPoll();
        unregisterGamepadListeners();
        AudioOutputController.getInstance().removeListener(audioOutputListener);
        ExternalDisplayController.getInstance().removeListener(extDisplayListener);
        if (activeProgress != null && activeProgress.isShowing()) activeProgress.dismiss();
        activeProgress = null;
        super.onDestroy();
    }

    private void registerGamepadListeners() {
        GamepadServer.addDeviceListener(gamepadServerListener);
        if (gamepadListenerRegistered) return;
        InputManager im = (InputManager) getSystemService(Context.INPUT_SERVICE);
        if (im != null) {
            try {
                im.registerInputDeviceListener(gamepadInputListener, uiHandler);
                gamepadListenerRegistered = true;
            } catch (Throwable ignored) {}
        }
    }

    private void unregisterGamepadListeners() {
        GamepadServer.removeDeviceListener(gamepadServerListener);
        if (!gamepadListenerRegistered) return;
        gamepadListenerRegistered = false;
        InputManager im = (InputManager) getSystemService(Context.INPUT_SERVICE);
        if (im != null) {
            try {
                im.unregisterInputDeviceListener(gamepadInputListener);
            } catch (Throwable ignored) {}
        }
    }

    private void refreshGamepadSection() {
        if (!isFinishing() && !isDestroyed() && SECTION_GAMEPAD.equals(section)) {
            render();
        }
    }

    private void startAudioPoll() {
        if (audioPollActive || !SECTION_AUDIO_OUTPUT.equals(section)) return;
        audioPollActive = true;
        uiHandler.removeCallbacks(audioPollTick);
        uiHandler.postDelayed(audioPollTick, AUDIO_POLL_INTERVAL_MS);
    }

    private void stopAudioPoll() {
        audioPollActive = false;
        uiHandler.removeCallbacks(audioPollTick);
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (UiKit.isDark(this) != p.dark || I18n.version() != i18nVer) {
            recreate();
            return;
        }
        page.refreshHorizontalPadding();
        if (SECTION_CUTOUT.equals(section)) {
            page.root.post(this::refreshCutoutHint);
        }
    }

    @Override
    public void onRequestPermissionsResult(int req, String[] perms, int[] grants) {
        super.onRequestPermissionsResult(req, perms, grants);
        if (req == REQ_STORAGE) {
            if (pendingStorageCheck) {
                pendingStorageCheck = false;
                Toast.makeText(this,
                    Distro.hasAllFilesAccess(this) ? I18n.t(S.main_storage_granted_legacy) : I18n.t(S.main_storage_denied_legacy),
                    Toast.LENGTH_LONG).show();
            }
            lastStorageGranted = Distro.hasAllFilesAccess(this);
            if (SECTION_BINDS.equals(section)) render();
        }
    }

    private void render() {
        page.col.removeAllViews();
        cutoutDetectTv = null;
        switch (section) {
            case SECTION_APP_LANG: renderAppLang(); break;
            case SECTION_STATUS_BAR: renderStatusBar(); break;
            case SECTION_CUTOUT: renderCutout(); break;
            case SECTION_IME_MODE: renderImeMode(); break;
            case SECTION_BACK_MODE: renderBackMode(); break;
            case SECTION_INPUT_CONTROLS: renderInputControls(); break;
            case SECTION_GAMEPAD: renderGamepad(); break;
            case SECTION_EXT_DISPLAY: renderExtDisplay(); break;
            case SECTION_AUDIO_OUTPUT: renderAudioOutput(); break;
            case SECTION_NETWORK: renderNetwork(); break;
            case SECTION_LANG: renderLang(); break;
            case SECTION_BINDS: renderBinds(); break;
            case SECTION_VK_ICD: renderVkIcd(); break;
            case SECTION_HUD: renderHud(); break;
            case SECTION_STORAGE: renderStorage(); break;
            case SECTION_RELIABILITY: ReliabilityUi.renderReliabilitySection(this, p, page, this::render); break;
            case SECTION_ABOUT: renderAbout(); break;
            case SECTION_SPONSOR: renderSponsor(); break;
            default: renderStatusBar(); break;
        }
    }

    /* ======================== 0. APP LANGUAGE ======================== */

    private void renderAppLang() {
        page.setTitle(I18n.t(S.setsec_app_lang_title));
        page.setSubtitle(I18n.t(S.setsec_app_lang_sub));

        String cfg = Distro.getAppLang(this);
        List<I18n.LangInfo> langs = I18n.availableLanguages();
        String sysResolved = I18n.resolveSystemTag(I18nAndroid.systemLocale(getResources().getConfiguration()), langs);
        I18n.LangInfo sysInfo = I18n.findLanguage(sysResolved);
        String sysName = sysInfo != null ? sysInfo.nativeName : sysResolved;

        LinearLayout card = UiKit.groupedCard(this, p);
        card.addView(UiKit.optionRow(this, p, I18n.t(S.common_follow_system),
            I18n.t(S.setsec_app_lang_sys_sub, sysName), cfg.isEmpty(), () -> applyAppLang("", sysName)));
        for (I18n.LangInfo info : langs) {
            card.addView(UiKit.hairline(this, p, 18));
            String sub = info.englishName.equals(info.nativeName)
                ? info.tag
                : (info.englishName + " · " + info.tag);
            card.addView(UiKit.optionRow(this, p, info.nativeName, sub,
                info.tag.equalsIgnoreCase(cfg), () -> applyAppLang(info.tag, info.nativeName)));
        }
        page.col.addView(card, UiKit.lpMatchWrap(this, 6, 0));
        page.col.addView(footerNote(I18n.t(S.setsec_app_lang_footer)));
    }

    private void applyAppLang(String tag, String displayLabel) {
        String prevCfg = Distro.getAppLang(this);
        if (prevCfg.equalsIgnoreCase(I18n.normalizeConfiguredTag(tag))) return;
        I18nAndroid.setAppLang(this, tag);
        i18nVer = I18n.version();
        Toast.makeText(this, I18n.t(S.setsec_app_lang_switched, displayLabel), Toast.LENGTH_SHORT).show();
        render();
    }

    /* ======================== 1. STATUS BAR ======================== */

    private void renderStatusBar() {
        page.setTitle(I18n.t(S.main_set_status_bar));
        page.setSubtitle(I18n.t(S.setsec_sb_sub));

        String cur = Distro.getStatusBarMode(this);
        String[][] opts = {
            { DesktopLogic.STATUS_BAR_LANDSCAPE, I18n.t(S.setsec_sb_land_title), I18n.t(S.setsec_sb_land_sub) },
            { DesktopLogic.STATUS_BAR_HIDE, I18n.t(S.distro_status_bar_hide), I18n.t(S.setsec_sb_hide_sub) },
            { DesktopLogic.STATUS_BAR_SHOW, I18n.t(S.distro_status_bar_show), I18n.t(S.setsec_sb_show_sub) }
        };
        LinearLayout card = UiKit.groupedCard(this, p);
        for (int i = 0; i < opts.length; i++) {
            if (i > 0) card.addView(UiKit.hairline(this, p, 18));
            String key = opts[i][0];
            card.addView(UiKit.optionRow(this, p, opts[i][1], opts[i][2], key.equals(cur), () -> {
                if (!key.equals(cur)) {
                    Distro.setStatusBarMode(this, key);
                    WaylandServer.refreshDisplaySettings();
                    render();
                }
            }));
        }
        page.col.addView(card, UiKit.lpMatchWrap(this, 6, 0));
    }

    /* ======================== 2. DISPLAY CUTOUT ======================== */

    private void renderCutout() {
        page.setTitle(I18n.t(S.main_set_cutout));
        page.setSubtitle(I18n.t(S.setsec_cut_sub));

        int cur = Distro.getCutoutMaxDp(this);

        /* Top detection status card */
        LinearLayout infoCard = surfaceCard();
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.addView(UiKit.text(this, I18n.t(S.setsec_cut_detect_title), 14.5f, p.textPrimary, UiKit.SANS_BOLD),
            new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        head.addView(UiKit.pill(this, Distro.cutoutMaxDpLabel(cur), p.accentSoft, p.accentText, 0, 24, 11.5f, 999f));
        infoCard.addView(head);

        cutoutDetectTv = UiKit.text(this, formatCutoutDetectText(), 13f, p.textSecondary, UiKit.SANS);
        cutoutDetectTv.setPadding(0, dp(6), 0, 0);
        infoCard.addView(cutoutDetectTv);
        page.col.addView(infoCard, UiKit.lpMatchWrap(this, 6, 0));

        /* Preset options */
        page.col.addView(UiKit.sectionHeader(this, p, I18n.t(S.setsec_cut_sec_presets)));
        int[] vals = { 0, 36, 48, 64, DesktopLogic.CUTOUT_IGNORE_ALL };
        String[] titles = {
            I18n.t(S.distro_cutout_avoid),
            I18n.t(S.setsec_cut_le_dp, 36),
            I18n.t(S.setsec_cut_le_dp, 48),
            I18n.t(S.setsec_cut_le_dp, 64),
            I18n.t(S.distro_cutout_ignore_all)
        };
        String[] subs = {
            I18n.t(S.setsec_cut_avoid_sub),
            I18n.t(S.setsec_cut_36_sub),
            I18n.t(S.setsec_cut_48_sub),
            I18n.t(S.setsec_cut_64_sub),
            I18n.t(S.setsec_cut_all_sub)
        };
        LinearLayout presetCard = UiKit.groupedCard(this, p);
        for (int i = 0; i < vals.length; i++) {
            if (i > 0) presetCard.addView(UiKit.hairline(this, p, 18));
            int val = vals[i];
            presetCard.addView(UiKit.optionRow(this, p, titles[i], subs[i], cur == val, () -> {
                Distro.setCutoutMaxDp(this, val);
                WaylandServer.refreshDisplaySettings();
                render();
            }));
        }
        page.col.addView(presetCard, UiKit.lpMatchWrap(this, 0, 0));

        /* Inline custom threshold */
        page.col.addView(UiKit.sectionHeader(this, p, I18n.t(S.setsec_cut_sec_custom)));
        LinearLayout customCard = surfaceCard();
        UiKit.InputField field = UiKit.inputField(this, p, I18n.t(S.setsec_cut_custom_label),
            I18n.t(S.setsec_cut_custom_hint, DesktopLogic.CUTOUT_MAX_DP_LIMIT), cutoutDraft, false);
        field.edit.setInputType(InputType.TYPE_CLASS_NUMBER);
        watchDraft(field, v -> cutoutDraft = v);
        customCard.addView(field.root, UiKit.lpMatchWrap(this, 0, 0));

        TextView tip = UiKit.text(this, I18n.t(S.setsec_cut_custom_tip),
            12f, p.textSecondary, UiKit.SANS);
        tip.setPadding(dp(2), dp(8), dp(2), dp(12));
        customCard.addView(tip);

        LinearLayout applyBtn = UiKit.tonalButton(this, I18n.t(S.setsec_cut_apply_btn), 0, p.accentSoft, p.accentText, p.accentPressed);
        applyBtn.setOnClickListener(v -> {
            String raw = field.getTrimmed();
            if (raw.isEmpty()) {
                field.setError(I18n.t(S.setsec_cut_err_empty, DesktopLogic.CUTOUT_MAX_DP_LIMIT));
                return;
            }
            int parsed;
            try {
                parsed = Integer.parseInt(raw);
            } catch (NumberFormatException e) {
                field.setError(I18n.t(S.setsec_cut_err_nan, DesktopLogic.CUTOUT_MAX_DP_LIMIT));
                return;
            }
            if (parsed < 0 || parsed > DesktopLogic.CUTOUT_MAX_DP_LIMIT) {
                field.setError(I18n.t(S.setsec_cut_err_range, DesktopLogic.CUTOUT_MAX_DP_LIMIT));
                return;
            }
            cutoutDraft = Integer.toString(parsed);
            Distro.setCutoutMaxDp(this, parsed);
            WaylandServer.refreshDisplaySettings();
            Toast.makeText(this, I18n.t(S.setsec_cut_applied, Distro.cutoutMaxDpLabel(parsed)), Toast.LENGTH_SHORT).show();
            render();
        });
        customCard.addView(applyBtn, UiKit.lpWrap(this, 0, 0, 0, 0));
        page.col.addView(customCard, UiKit.lpMatchWrap(this, 0, 0));
    }

    private void refreshCutoutHint() {
        if (cutoutDetectTv != null && !isFinishing() && !isDestroyed()) {
            cutoutDetectTv.setText(formatCutoutDetectText());
        }
    }

    private String formatCutoutDetectText() {
        String hint = UiKit.detectCutoutHint(this);
        return hint.isEmpty() ? I18n.t(S.setsec_cut_none_detected)
            : I18n.t(S.setsec_cut_detected, hint);
    }

    /* ======================== 3. IME MODE ======================== */

    private void renderImeMode() {
        page.setTitle(I18n.t(S.main_set_ime_mode));
        page.setSubtitle(I18n.t(S.setsec_ime_sub));

        String cur = Distro.getImeMode(this);
        String[][] opts = {
            { DesktopLogic.IME_MODE_RESIZE, I18n.t(S.setsec_ime_resize_title), I18n.t(S.setsec_ime_resize_sub) },
            { DesktopLogic.IME_MODE_OVERLAY, I18n.t(S.distro_ime_overlay), I18n.t(S.setsec_ime_overlay_sub) }
        };
        LinearLayout card = UiKit.groupedCard(this, p);
        for (int i = 0; i < opts.length; i++) {
            if (i > 0) card.addView(UiKit.hairline(this, p, 18));
            String key = opts[i][0];
            card.addView(UiKit.optionRow(this, p, opts[i][1], opts[i][2], key.equals(cur), () -> {
                if (!key.equals(cur)) {
                    Distro.setImeMode(this, key);
                    WaylandServer.refreshDisplaySettings();
                    render();
                }
            }));
        }
        page.col.addView(card, UiKit.lpMatchWrap(this, 6, 0));
        page.col.addView(footerNote(I18n.t(S.setsec_ime_footer)));
    }

    /* ======================== 4. BACK MODE ======================== */

    private void renderBackMode() {
        page.setTitle(I18n.t(S.main_set_back_mode));
        page.setSubtitle(I18n.t(S.setsec_back_sub));

        String cur = Distro.getBackMode(this);
        String[][] opts = {
            { DesktopLogic.BACK_MODE_ESC, I18n.t(S.setsec_back_esc_title), I18n.t(S.setsec_back_esc_sub) },
            { DesktopLogic.BACK_MODE_NAV_BACK, I18n.t(S.distro_back_nav_back), I18n.t(S.setsec_back_nav_sub) },
            { DesktopLogic.BACK_MODE_BACKGROUND, I18n.t(S.distro_back_background), I18n.t(S.setsec_back_bg_sub) },
            { DesktopLogic.BACK_MODE_DOUBLE_CLOSE, I18n.t(S.distro_back_double_close), I18n.t(S.setsec_back_dbl_sub) },
            { DesktopLogic.BACK_MODE_IGNORE, I18n.t(S.distro_back_ignore), I18n.t(S.setsec_back_ignore_sub) }
        };
        LinearLayout card = UiKit.groupedCard(this, p);
        for (int i = 0; i < opts.length; i++) {
            if (i > 0) card.addView(UiKit.hairline(this, p, 18));
            String key = opts[i][0];
            card.addView(UiKit.optionRow(this, p, opts[i][1], opts[i][2], key.equals(cur), () -> {
                if (!key.equals(cur)) {
                    Distro.setBackMode(this, key);
                    render();
                }
            }));
        }
        page.col.addView(card, UiKit.lpMatchWrap(this, 6, 0));
        page.col.addView(footerNote(I18n.t(S.setsec_back_footer)));
    }

    /* ======================== 4b. INPUT CONTROLS ======================== */

    private void renderInputControls() {
        page.setTitle(I18n.t(S.main_set_input_controls));
        page.setSubtitle(I18n.t(S.setsec_input_sub));

        boolean trackpadMode = Distro.isTrackpadMode(this);
        float sens = Distro.getTrackpadSensitivity(this);
        boolean naturalScroll = Distro.isTrackpadNaturalScroll(this);
        boolean tapClick = Distro.isTrackpadTapClick(this);
        boolean railEnabled = Distro.isModRailEnabled(this);
        boolean dockRight = Distro.isModRailRight(this);
        boolean mmb3Enabled = Distro.isThreeFingerMmbEnabled(this);

        /* 1. Touch Input Mode */
        page.col.addView(UiKit.sectionHeader(this, p, I18n.t(S.setsec_input_mode_sec)));
        LinearLayout modeCard = UiKit.groupedCard(this, p);
        modeCard.addView(UiKit.optionRow(this, p, I18n.t(S.setsec_input_mode_direct_title),
            I18n.t(S.setsec_input_mode_direct_sub), !trackpadMode, () -> {
                if (trackpadMode) {
                    Distro.setTouchMode(this, Distro.TOUCH_MODE_DIRECT);
                    WaylandServer.refreshDisplaySettings();
                    render();
                }
            }));
        modeCard.addView(UiKit.hairline(this, p, 18));
        modeCard.addView(UiKit.optionRow(this, p, I18n.t(S.setsec_input_mode_trackpad_title),
            I18n.t(S.setsec_input_mode_trackpad_sub), trackpadMode, () -> {
                if (!trackpadMode) {
                    Distro.setTouchMode(this, Distro.TOUCH_MODE_TRACKPAD);
                    WaylandServer.refreshDisplaySettings();
                    render();
                }
            }));
        page.col.addView(modeCard, UiKit.lpMatchWrap(this, 0, 0));

        /* 2. Trackpad Options */
        page.col.addView(UiKit.sectionHeader(this, p, I18n.t(S.setsec_input_trackpad_sec)));
        LinearLayout tpCard = UiKit.groupedCard(this, p);
        final float[] sensVals = { 0.5f, 0.8f, 1.0f, 1.5f, 2.5f };
        final String[] sensLabels = { "0.5x", "0.8x", "1.0x", "1.5x", "2.5x" };
        int sensSel = 2;
        float bestDiff = Float.MAX_VALUE;
        for (int i = 0; i < sensVals.length; i++) {
            float d = Math.abs(sens - sensVals[i]);
            if (d < bestDiff) { bestDiff = d; sensSel = i; }
        }
        tpCard.addView(UiKit.segmentedRow(this, p, I18n.t(S.setsec_input_tp_sens_title),
            sensLabels, sensSel, idx -> {
                Distro.setTrackpadSensitivity(this, sensVals[idx]);
                WaylandServer.refreshDisplaySettings();
                render();
            }));
        tpCard.addView(UiKit.hairline(this, p, 18));
        Switch natSw = new Switch(this);
        natSw.setChecked(naturalScroll);
        natSw.setOnCheckedChangeListener((b, on) -> {
            Distro.setTrackpadNaturalScroll(this, on);
            WaylandServer.refreshDisplaySettings();
        });
        tpCard.addView(UiKit.settingsRow(this, p, I18n.t(S.setsec_input_tp_natural_title),
            I18n.t(S.setsec_input_tp_natural_sub), natSw, v -> natSw.toggle()));
        tpCard.addView(UiKit.hairline(this, p, 18));
        Switch tapSw = new Switch(this);
        tapSw.setChecked(tapClick);
        tapSw.setOnCheckedChangeListener((b, on) -> {
            Distro.setTrackpadTapClick(this, on);
            WaylandServer.refreshDisplaySettings();
        });
        tpCard.addView(UiKit.settingsRow(this, p, I18n.t(S.setsec_input_tp_tap_title),
            I18n.t(S.setsec_input_tp_tap_sub), tapSw, v -> tapSw.toggle()));
        page.col.addView(tpCard, UiKit.lpMatchWrap(this, 0, 0));

        /* 3. Floating Modifier & MMB Rail */
        page.col.addView(UiKit.sectionHeader(this, p, I18n.t(S.setsec_input_rail_sec)));
        LinearLayout railCard = UiKit.groupedCard(this, p);
        Switch railSw = new Switch(this);
        railSw.setChecked(railEnabled);
        railSw.setOnCheckedChangeListener((b, on) -> {
            Distro.setModRailEnabled(this, on);
            WaylandServer.refreshDisplaySettings();
            render();
        });
        railCard.addView(UiKit.settingsRow(this, p, I18n.t(S.setsec_input_rail_title),
            I18n.t(S.setsec_input_rail_sub), railSw, v -> railSw.toggle()));
        page.col.addView(railCard, UiKit.lpMatchWrap(this, 0, 0));

        page.col.addView(UiKit.sectionHeader(this, p, I18n.t(S.setsec_input_rail_edge_sec)));
        LinearLayout edgeCard = UiKit.groupedCard(this, p);
        edgeCard.addView(UiKit.optionRow(this, p, I18n.t(S.setsec_input_rail_edge_left),
            I18n.t(S.setsec_input_rail_edge_left_sub), !dockRight, () -> {
                if (dockRight) {
                    Distro.setModRailRight(this, false);
                    WaylandServer.refreshDisplaySettings();
                    render();
                }
            }));
        edgeCard.addView(UiKit.hairline(this, p, 18));
        edgeCard.addView(UiKit.optionRow(this, p, I18n.t(S.setsec_input_rail_edge_right),
            I18n.t(S.setsec_input_rail_edge_right_sub), dockRight, () -> {
                if (!dockRight) {
                    Distro.setModRailRight(this, true);
                    WaylandServer.refreshDisplaySettings();
                    render();
                }
            }));
        page.col.addView(edgeCard, UiKit.lpMatchWrap(this, 0, 0));

        /* 4. 3-Finger Drag Middle Click */
        page.col.addView(UiKit.sectionHeader(this, p, I18n.t(S.setsec_input_gesture_sec)));
        LinearLayout gestCard = UiKit.groupedCard(this, p);
        Switch mmb3Sw = new Switch(this);
        mmb3Sw.setChecked(mmb3Enabled);
        mmb3Sw.setOnCheckedChangeListener((b, on) -> {
            Distro.setThreeFingerMmbEnabled(this, on);
            WaylandServer.refreshDisplaySettings();
        });
        gestCard.addView(UiKit.settingsRow(this, p, I18n.t(S.setsec_input_three_finger_title),
            I18n.t(S.setsec_input_three_finger_sub), mmb3Sw, v -> mmb3Sw.toggle()));
        page.col.addView(gestCard, UiKit.lpMatchWrap(this, 0, 0));

        page.col.addView(footerNote(I18n.t(S.setsec_input_footer)));
    }

    /* ======================== 4b2. GAMEPAD ======================== */

    private void renderGamepad() {
        page.setTitle(I18n.t(S.main_set_gamepad));
        page.setSubtitle(I18n.t(S.setsec_gamepad_sub));

        boolean gpEnabled = Distro.isGamepadEnabled(this);
        boolean rumbleOn = Distro.isGamepadRumbleEnabled(this);

        /* 1. Bridge & Rumble Toggles */
        page.col.addView(UiKit.sectionHeader(this, p, I18n.t(S.setsec_gamepad_sec_options)));
        LinearLayout optCard = UiKit.groupedCard(this, p);
        Switch bridgeSw = new Switch(this);
        bridgeSw.setChecked(gpEnabled);
        bridgeSw.setOnCheckedChangeListener((b, on) -> {
            Distro.setGamepadEnabled(this, on);
            GamepadServer.setEnabled(this, on);
            render();
        });
        optCard.addView(UiKit.settingsRow(this, p, I18n.t(S.setsec_gamepad_bridge_title),
            I18n.t(S.setsec_gamepad_bridge_sub), bridgeSw, v -> bridgeSw.toggle()));
        optCard.addView(UiKit.hairline(this, p, 18));

        Switch rumbleSw = new Switch(this);
        rumbleSw.setChecked(rumbleOn);
        rumbleSw.setOnCheckedChangeListener((b, on) -> {
            Distro.setGamepadRumbleEnabled(this, on);
            GamepadServer.setRumbleEnabled(on);
        });
        optCard.addView(UiKit.settingsRow(this, p, I18n.t(S.setsec_gamepad_rumble_title),
            I18n.t(S.setsec_gamepad_rumble_sub), rumbleSw, v -> rumbleSw.toggle()));
        page.col.addView(optCard, UiKit.lpMatchWrap(this, 0, 0));

        /* 2. Connected Gamepads + Test Rumble */
        page.col.addView(UiKit.sectionHeader(this, p, I18n.t(S.setsec_gamepad_sec_devices)));
        List<GamepadServer.DeviceInfo> devs = GamepadServer.listDevices();
        LinearLayout devCard = UiKit.groupedCard(this, p);
        if (devs.isEmpty()) {
            devCard.addView(UiKit.settingsRow(this, p, I18n.t(S.setsec_gamepad_empty_title),
                I18n.t(S.setsec_gamepad_empty_sub), null, null));
        } else {
            for (int i = 0; i < devs.size(); i++) {
                if (i > 0) devCard.addView(UiKit.hairline(this, p, 18));
                final GamepadServer.DeviceInfo d = devs.get(i);
                String motorSub;
                if (d.motorCount >= 2) {
                    motorSub = I18n.t(S.setsec_gamepad_dev_motors_dual, d.slot, d.motorCount);
                } else if (d.motorCount == 1) {
                    motorSub = I18n.t(S.setsec_gamepad_dev_motors_single, d.slot);
                } else {
                    motorSub = I18n.t(S.setsec_gamepad_dev_motors_none, d.slot);
                }
                LinearLayout testBtn = UiKit.tonalButton(this, I18n.t(S.setsec_gamepad_test_btn), 0,
                    d.rumbleSupported ? p.accentSoft : p.surfaceMuted,
                    d.rumbleSupported ? p.accentText : p.textTertiary,
                    d.rumbleSupported ? p.accentPressed : p.surfacePressed);
                testBtn.setMinimumHeight(dp(34));
                testBtn.setPadding(dp(12), dp(6), dp(12), dp(6));
                testBtn.setEnabled(d.rumbleSupported);
                testBtn.setAlpha(d.rumbleSupported ? 1f : 0.55f);
                testBtn.setOnClickListener(v -> {
                    boolean ok = GamepadServer.testRumble(d.slot, 48000, 32000, 350);
                    Toast.makeText(this,
                        I18n.t(ok ? S.setsec_gamepad_test_ok : S.setsec_gamepad_test_failed, d.name),
                        Toast.LENGTH_SHORT).show();
                });
                devCard.addView(UiKit.settingsRow(this, p, d.name, motorSub, testBtn, null));
            }
        }
        page.col.addView(devCard, UiKit.lpMatchWrap(this, 0, 0));

        LinearLayout refreshBtn = UiKit.tonalButton(this, I18n.t(S.common_refresh), R.drawable.ic_refresh,
            p.surfaceMuted, p.textPrimary, p.surfacePressed);
        refreshBtn.setMinimumHeight(dp(34));
        refreshBtn.setPadding(dp(12), dp(6), dp(14), dp(6));
        refreshBtn.setOnClickListener(v -> render());
        page.col.addView(refreshBtn, UiKit.lpWrap(this, 0, 12, 0, 0));

        page.col.addView(footerNote(I18n.t(S.setsec_gamepad_footer)));
    }

    /* ======================== 4c. EXTERNAL DISPLAY ======================== */

    private void renderExtDisplay() {
        page.setTitle(I18n.t(S.main_set_ext_display));
        page.setSubtitle(I18n.t(S.setsec_ext_sub));

        ExternalDisplayController edc = ExternalDisplayController.getInstance();
        boolean projecting = ExternalDisplayController.isProjecting();
        boolean connected = edc.hasAvailableDisplay();
        ExternalDisplayLogic.DisplaySpec disp = projecting
            ? edc.getActiveDisplay()
            : edc.getPrimaryAvailableDisplay();
        ExternalDisplayLogic.ExternalViewport vp = projecting ? edc.getActiveViewport() : null;

        /* 1. Live Connection & Projection Status Card */
        LinearLayout statusCard = surfaceCard();
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.addView(UiKit.text(this, I18n.t(S.setsec_ext_status_title), 14.5f, p.textPrimary, UiKit.SANS_BOLD),
            new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        String statusBadge = projecting
            ? I18n.t(S.ext_status_projecting)
            : (connected ? I18n.t(S.ext_status_connected) : I18n.t(S.setsec_ext_status_none));
        int statusBg = projecting ? p.greenPill : (connected ? p.accentSoft : p.surfaceMuted);
        int statusFg = projecting ? p.greenPillText : (connected ? p.accentText : p.textSecondary);
        head.addView(UiKit.pill(this, statusBadge, statusBg, statusFg, 0, 24, 11.5f, 999f));
        statusCard.addView(head);

        String bodyTxt;
        if (projecting) {
            String dispLabel = (disp != null && disp.physW > 0)
                ? disp.shortLabel()
                : edc.connectedDisplayLabel();
            if (dispLabel == null || dispLabel.isEmpty()) dispLabel = I18n.t(S.ext_display_generic);
            if (vp != null && vp.effectivePhysW() > 0 && vp.effectivePhysH() > 0) {
                bodyTxt = dispLabel + "\n" + I18n.t(S.setsec_ext_status_viewport,
                    vp.effectivePhysW(), vp.effectivePhysH(), vp.logicalW(), vp.logicalH());
            } else {
                bodyTxt = dispLabel;
            }
        } else if (connected) {
            String dispLabel = (disp != null && disp.physW > 0)
                ? disp.shortLabel()
                : edc.connectedDisplayLabel();
            if (dispLabel == null || dispLabel.isEmpty()) dispLabel = I18n.t(S.ext_display_generic);
            bodyTxt = dispLabel + "\n" + I18n.t(S.setsec_ext_status_ready_sub);
        } else {
            bodyTxt = I18n.t(S.setsec_ext_status_none_sub);
        }
        TextView bodyTv = UiKit.text(this, bodyTxt, 13f, p.textSecondary, UiKit.SANS);
        bodyTv.setPadding(0, dp(6), 0, (projecting || connected) ? dp(12) : 0);
        statusCard.addView(bodyTv);

        if (projecting || connected) {
            LinearLayout btns = buttonRow();
            if (projecting) {
                LinearLayout openPad = UiKit.tonalButton(this, I18n.t(S.ext_btn_open_touchpad),
                    R.drawable.ic_display, p.accentSoft, p.accentText, p.accentPressed);
                openPad.setOnClickListener(v -> {
                    Intent i = new Intent(this, TouchpadControllerActivity.class);
                    i.addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                    startActivity(i);
                });
                btns.addView(openPad);
                LinearLayout stopBtn = UiKit.tonalButton(this, I18n.t(S.ext_btn_return_phone),
                    0, p.surfaceMuted, p.textPrimary, p.surfacePressed);
                stopBtn.setOnClickListener(v -> edc.stopProjection(true));
                btns.addView(stopBtn, UiKit.lpWrap(this, 8, 0, 0, 0));
            } else {
                LinearLayout startBtn = UiKit.tonalButton(this, I18n.t(S.ext_btn_project),
                    R.drawable.ic_display, p.accentSoft, p.accentText, p.accentPressed);
                startBtn.setOnClickListener(v -> edc.startProjection(this, 0, 0));
                btns.addView(startBtn);
            }
            statusCard.addView(btns);
        }
        page.col.addView(statusCard, UiKit.lpMatchWrap(this, 6, 0));

        /* 2. Behavior Toggles */
        page.col.addView(UiKit.sectionHeader(this, p, I18n.t(S.setsec_ext_sec_behavior)));
        LinearLayout behCard = UiKit.groupedCard(this, p);
        Switch autoSw = new Switch(this);
        autoSw.setChecked(Distro.isExtAutoProjectEnabled(this));
        autoSw.setOnCheckedChangeListener((b, on) -> Distro.setExtAutoProjectEnabled(this, on));
        behCard.addView(UiKit.settingsRow(this, p, I18n.t(S.setsec_ext_auto_project_title),
            I18n.t(S.setsec_ext_auto_project_sub), autoSw, v -> autoSw.toggle()));
        behCard.addView(UiKit.hairline(this, p, 18));
        Switch dimSw = new Switch(this);
        dimSw.setChecked(Distro.isExtOledDimEnabled(this));
        dimSw.setOnCheckedChangeListener((b, on) -> Distro.setExtOledDimEnabled(this, on));
        behCard.addView(UiKit.settingsRow(this, p, I18n.t(S.setsec_ext_oled_dim_title),
            I18n.t(S.setsec_ext_oled_dim_sub), dimSw, v -> dimSw.toggle()));
        behCard.addView(UiKit.hairline(this, p, 18));
        String curDockPos = Distro.getExtDockPos(this);
        String[] dockLabels = {
            I18n.t(S.ext_dock_pos_bottom),
            I18n.t(S.ext_dock_pos_top),
            I18n.t(S.ext_dock_pos_left),
            I18n.t(S.ext_dock_pos_right)
        };
        int dockSel = 0;
        for (int i = 0; i < ExternalDisplayLogic.DOCK_POSITIONS.length; i++) {
            if (ExternalDisplayLogic.DOCK_POSITIONS[i].equals(curDockPos)) {
                dockSel = i;
                break;
            }
        }
        behCard.addView(UiKit.segmentedRow(this, p, I18n.t(S.setsec_ext_dock_pos_title),
            dockLabels, dockSel, idx -> {
                String nextPos = ExternalDisplayLogic.DOCK_POSITIONS[idx];
                if (!nextPos.equals(curDockPos)) {
                    Distro.setExtDockPos(this, nextPos);
                    ExternalDisplayController.getInstance().onDockSettingsChanged();
                    render();
                }
            }));
        behCard.addView(UiKit.hairline(this, p, 18));
        String extAudioSummary = AudioOutputController.getInstance().currentSummaryLabel(this);
        lastExtAudioSummary = extAudioSummary;
        behCard.addView(UiKit.settingsRow(this, p, I18n.t(S.main_set_audio_output),
            I18n.t(S.setsec_ext_audio_output_sub),
            valueChevron(extAudioSummary),
            v -> startActivity(SettingsSectionActivity.intent(this, SECTION_AUDIO_OUTPUT))));
        page.col.addView(behCard, UiKit.lpMatchWrap(this, 0, 0));

        /* 2b. Physical Keyboard Input Mode */
        page.col.addView(UiKit.sectionHeader(this, p, I18n.t(S.setsec_ext_sec_hw_kbd)));
        String curHwKbd = Distro.getExtHwKbdMode(this);
        String[][] hwKbdOpts = {
            { Distro.EXT_HW_KBD_DIRECT,      I18n.t(S.setsec_ext_hw_kbd_direct_title),  I18n.t(S.setsec_ext_hw_kbd_direct_sub) },
            { Distro.EXT_HW_KBD_ANDROID_IME, I18n.t(S.setsec_ext_hw_kbd_android_title), I18n.t(S.setsec_ext_hw_kbd_android_sub) }
        };
        LinearLayout hwKbdCard = UiKit.groupedCard(this, p);
        for (int i = 0; i < hwKbdOpts.length; i++) {
            if (i > 0) hwKbdCard.addView(UiKit.hairline(this, p, 18));
            String key = hwKbdOpts[i][0];
            hwKbdCard.addView(UiKit.optionRow(this, p, hwKbdOpts[i][1], hwKbdOpts[i][2], key.equals(curHwKbd), () -> {
                if (!key.equals(curHwKbd)) {
                    Distro.setExtHwKbdMode(this, key);
                    ExternalDisplayController.getInstance().onHwKbdSettingsChanged();
                    render();
                }
            }));
        }
        page.col.addView(hwKbdCard, UiKit.lpMatchWrap(this, 0, 0));

        /* 2c. Graphics Tablet (Stylus) */
        page.col.addView(UiKit.sectionHeader(this, p, I18n.t(S.setsec_ext_sec_tablet)));
        LinearLayout tabletCard = UiKit.groupedCard(this, p);

        String curTabletMode = Distro.getExtTabletMode(this);
        String[] tabletModeLabels = {
            I18n.t(S.setsec_ext_tablet_mode_hybrid),
            I18n.t(S.setsec_ext_tablet_mode_pen_only),
            I18n.t(S.setsec_ext_tablet_mode_off)
        };
        int tabletModeSel = 0;
        for (int i = 0; i < GraphicsTabletLogic.MODES.length; i++) {
            if (GraphicsTabletLogic.MODES[i].equals(curTabletMode)) {
                tabletModeSel = i;
                break;
            }
        }
        tabletCard.addView(UiKit.segmentedRow(this, p, I18n.t(S.setsec_ext_tablet_mode_title),
            tabletModeLabels, tabletModeSel, idx -> {
                String nextMode = GraphicsTabletLogic.MODES[idx];
                if (!nextMode.equals(curTabletMode)) {
                    Distro.setExtTabletMode(this, nextMode);
                    ExternalDisplayController.getInstance().notifySettingsChanged();
                    render();
                }
            }));
        TextView tabletModeCap = UiKit.text(this, I18n.t(S.setsec_ext_tablet_mode_sub), 12f, p.textSecondary, UiKit.SANS);
        tabletModeCap.setPadding(dp(18), 0, dp(16), dp(12));
        tabletCard.addView(tabletModeCap);

        tabletCard.addView(UiKit.hairline(this, p, 18));
        Switch propSw = new Switch(this);
        propSw.setChecked(Distro.isExtTabletForceProportions(this));
        propSw.setOnCheckedChangeListener((b, on) -> {
            Distro.setExtTabletForceProportions(this, on);
            ExternalDisplayController.getInstance().notifySettingsChanged();
        });
        tabletCard.addView(UiKit.settingsRow(this, p, I18n.t(S.setsec_ext_tablet_prop_title),
            I18n.t(S.setsec_ext_tablet_prop_sub), propSw, v -> propSw.toggle()));

        tabletCard.addView(UiKit.hairline(this, p, 18));
        float curAreaScale = Distro.getExtTabletAreaScale(this);
        String[] areaLabels = { "100%", "75%", "50%" };
        int areaSel = 0;
        float bestAreaDiff = Float.MAX_VALUE;
        for (int i = 0; i < GraphicsTabletLogic.AREA_SCALE_PRESETS.length; i++) {
            float d = Math.abs(curAreaScale - GraphicsTabletLogic.AREA_SCALE_PRESETS[i]);
            if (d < bestAreaDiff) {
                bestAreaDiff = d;
                areaSel = i;
            }
        }
        final int initAreaSel = areaSel;
        tabletCard.addView(UiKit.segmentedRow(this, p, I18n.t(S.setsec_ext_tablet_area_title),
            areaLabels, initAreaSel, idx -> {
                if (idx != initAreaSel) {
                    Distro.setExtTabletAreaScale(this, GraphicsTabletLogic.AREA_SCALE_PRESETS[idx]);
                    ExternalDisplayController.getInstance().notifySettingsChanged();
                    render();
                }
            }));

        tabletCard.addView(UiKit.hairline(this, p, 18));
        String curCursorStyle = Distro.getExtTabletCursorStyle(this);
        String[] cursorLabels = {
            I18n.t(S.setsec_ext_tablet_cursor_auto),
            I18n.t(S.setsec_ext_tablet_cursor_reticle)
        };
        int cursorSel = 0;
        for (int i = 0; i < GraphicsTabletLogic.CURSOR_STYLES.length; i++) {
            if (GraphicsTabletLogic.CURSOR_STYLES[i].equals(curCursorStyle)) {
                cursorSel = i;
                break;
            }
        }
        tabletCard.addView(UiKit.segmentedRow(this, p, I18n.t(S.setsec_ext_tablet_cursor_title),
            cursorLabels, cursorSel, idx -> {
                String nextStyle = GraphicsTabletLogic.CURSOR_STYLES[idx];
                if (!nextStyle.equals(curCursorStyle)) {
                    Distro.setExtTabletCursorStyle(this, nextStyle);
                    WaylandServer.setTabletCursorMode(GraphicsTabletLogic.cursorStyleToNativeInt(nextStyle));
                    ExternalDisplayController.getInstance().notifySettingsChanged();
                    render();
                }
            }));

        tabletCard.addView(UiKit.hairline(this, p, 18));
        Switch hideDockSw = new Switch(this);
        hideDockSw.setChecked(Distro.isExtTabletHideDockInPenOnly(this));
        hideDockSw.setOnCheckedChangeListener((b, on) -> {
            Distro.setExtTabletHideDockInPenOnly(this, on);
            ExternalDisplayController.getInstance().notifySettingsChanged();
        });
        tabletCard.addView(UiKit.settingsRow(this, p, I18n.t(S.setsec_ext_tablet_hide_dock_title),
            I18n.t(S.setsec_ext_tablet_hide_dock_sub), hideDockSw, v -> hideDockSw.toggle()));

        tabletCard.addView(UiKit.hairline(this, p, 18));
        Switch leftHandSw = new Switch(this);
        leftHandSw.setChecked(Distro.isExtTabletLeftHanded(this));
        leftHandSw.setOnCheckedChangeListener((b, on) -> {
            Distro.setExtTabletLeftHanded(this, on);
            ExternalDisplayController.getInstance().notifySettingsChanged();
        });
        tabletCard.addView(UiKit.settingsRow(this, p, I18n.t(S.setsec_ext_tablet_left_handed_title),
            I18n.t(S.setsec_ext_tablet_left_handed_sub), leftHandSw, v -> leftHandSw.toggle()));

        page.col.addView(tabletCard, UiKit.lpMatchWrap(this, 0, 0));

        /* 2d. File Dialogs While Projecting */
        page.col.addView(UiKit.sectionHeader(this, p, I18n.t(S.setsec_ext_sec_file_dialog)));
        String curFileDlg = Distro.getExtFileDialogMode(this);
        String[][] fileDlgOpts = {
            { Distro.EXT_FILE_DIALOG_LINUX,   I18n.t(S.setsec_ext_file_linux_title),   I18n.t(S.setsec_ext_file_linux_sub) },
            { Distro.EXT_FILE_DIALOG_ANDROID, I18n.t(S.setsec_ext_file_android_title), I18n.t(S.setsec_ext_file_android_sub) }
        };
        LinearLayout fileDlgCard = UiKit.groupedCard(this, p);
        for (int i = 0; i < fileDlgOpts.length; i++) {
            if (i > 0) fileDlgCard.addView(UiKit.hairline(this, p, 18));
            String key = fileDlgOpts[i][0];
            fileDlgCard.addView(UiKit.optionRow(this, p, fileDlgOpts[i][1], fileDlgOpts[i][2], key.equals(curFileDlg), () -> {
                if (!key.equals(curFileDlg)) {
                    Distro.setExtFileDialogMode(this, key);
                    PortalBridge.syncFileChooserPolicy(this);
                    render();
                }
            }));
        }
        page.col.addView(fileDlgCard, UiKit.lpMatchWrap(this, 0, 0));

        /* 3. Resolution & Scaling Presets */
        page.col.addView(UiKit.sectionHeader(this, p, I18n.t(S.setsec_ext_sec_res)));
        String curRes = Distro.getExtResolution(this);
        String[][] resOpts = {
            { Distro.EXT_RES_AUTO,      I18n.t(S.setsec_ext_res_auto_title),      I18n.t(S.setsec_ext_res_auto_sub) },
            { Distro.EXT_RES_NATIVE_1X, I18n.t(S.setsec_ext_res_native_1x_title), I18n.t(S.setsec_ext_res_native_1x_sub) },
            { Distro.EXT_RES_NATIVE_2X, I18n.t(S.setsec_ext_res_native_2x_title), I18n.t(S.setsec_ext_res_native_2x_sub) },
            { Distro.EXT_RES_1080P_FIT, I18n.t(S.setsec_ext_res_1080p_title),     I18n.t(S.setsec_ext_res_1080p_sub) },
            { Distro.EXT_RES_720P_FIT,  I18n.t(S.setsec_ext_res_720p_title),      I18n.t(S.setsec_ext_res_720p_sub) }
        };
        LinearLayout resCard = UiKit.groupedCard(this, p);
        for (int i = 0; i < resOpts.length; i++) {
            if (i > 0) resCard.addView(UiKit.hairline(this, p, 18));
            String key = resOpts[i][0];
            resCard.addView(UiKit.optionRow(this, p, resOpts[i][1], resOpts[i][2], key.equals(curRes), () -> {
                if (!key.equals(curRes)) {
                    Distro.setExtResolution(this, key);
                    ExternalDisplayController.getInstance().onDisplaySettingsChanged();
                    render();
                }
            }));
        }
        page.col.addView(resCard, UiKit.lpMatchWrap(this, 0, 0));

        page.col.addView(footerNote(I18n.t(S.setsec_ext_footer)));
    }

    /* ======================== 4d. AUDIO OUTPUT ======================== */

    private String computeAudioRenderSignature() {
        AudioOutputController aoc = AudioOutputController.getInstance();
        AudioOutputLogic.SavedPreference pref = aoc.getSavedPreference();
        AudioOutputLogic.ResolutionResult res = aoc.getResolution();
        List<AudioOutputLogic.DeviceSpec> devices = aoc.getAvailableDevices();
        boolean pulseRunning = PulseServer.isRunning();
        boolean hasActive = res != null && res.hasActiveStreams;
        boolean isOverridden = res != null && res.routeOverridden;
        int status = res != null ? res.status : AudioOutputLogic.STATUS_AUTO;
        int matchedId = (res != null && res.matchedDevice != null) ? res.matchedDevice.id : 0;
        int actualId = (res != null && res.actualDevice != null) ? res.actualDevice.id : 0;
        String actualLabel = aoc.currentActualRouteLabel();
        StringBuilder sb = new StringBuilder(128);
        sb.append(pulseRunning ? '1' : '0')
            .append('|').append(hasActive ? '1' : '0')
            .append('|').append(isOverridden ? '1' : '0')
            .append('|').append(status)
            .append('|').append(matchedId)
            .append('|').append(actualId)
            .append('|').append(actualLabel)
            .append('|').append(pref != null ? pref.mode : "")
            .append('|').append(pref != null ? pref.deviceKey : "")
            .append('|').append(pref != null ? pref.deviceType : 0)
            .append('|').append(pref != null ? pref.deviceLabel : "");
        if (devices != null) {
            sb.append('|').append(devices.size());
            for (AudioOutputLogic.DeviceSpec d : devices) {
                sb.append(';').append(d.id)
                    .append(',').append(d.type)
                    .append(',').append(AudioOutputController.devicePrimaryLabel(d))
                    .append(',').append(AudioOutputController.deviceSubtitle(d));
            }
        }
        return sb.toString();
    }

    private void renderAudioSectionIfChanged() {
        if (isFinishing() || isDestroyed()) return;
        if (SECTION_AUDIO_OUTPUT.equals(section)) {
            String sig = computeAudioRenderSignature();
            if (!sig.equals(lastAudioRenderSig)) {
                render();
            }
        } else if (SECTION_EXT_DISPLAY.equals(section)) {
            String summary = AudioOutputController.getInstance().currentSummaryLabel(this);
            if (!summary.equals(lastExtAudioSummary)) {
                render();
            }
        }
    }

    private void renderAudioOutput() {
        page.setTitle(I18n.t(S.main_set_audio_output));
        page.setSubtitle(I18n.t(S.setsec_audio_sub));
        lastAudioRenderSig = computeAudioRenderSignature();

        AudioOutputController aoc = AudioOutputController.getInstance();
        AudioOutputLogic.SavedPreference pref = aoc.getSavedPreference();
        AudioOutputLogic.ResolutionResult res = aoc.getResolution();
        List<AudioOutputLogic.DeviceSpec> devices = aoc.getAvailableDevices();
        boolean pulseRunning = PulseServer.isRunning();
        boolean hasActive = res != null && res.hasActiveStreams;
        boolean isOverridden = res != null && res.routeOverridden;
        boolean isOffline = res != null && res.status == AudioOutputLogic.STATUS_FALLBACK_UNPLUGGED;
        String actualLabel = aoc.currentActualRouteLabel();

        /* 1. Live Status Card */
        LinearLayout statusCard = surfaceCard();
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.addView(UiKit.text(this, I18n.t(S.setsec_audio_status_title), 14.5f, p.textPrimary, UiKit.SANS_BOLD),
            new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        String statusBadge = hasActive
            ? I18n.t(S.audio_status_playing)
            : (pulseRunning ? I18n.t(S.common_ready) : I18n.t(S.audio_status_idle));
        int statusBg = hasActive ? p.greenPill : (pulseRunning ? p.accentSoft : p.surfaceMuted);
        int statusFg = hasActive ? p.greenPillText : (pulseRunning ? p.accentText : p.textSecondary);
        head.addView(UiKit.pill(this, statusBadge, statusBg, statusFg, 0, 24, 11.5f, 999f));
        statusCard.addView(head);

        StringBuilder bodySb = new StringBuilder();
        if (pref == null || pref.isAuto()) {
            bodySb.append(I18n.t(S.setsec_audio_pref_auto));
        } else if (res != null && res.status == AudioOutputLogic.STATUS_MATCHED && res.matchedDevice != null) {
            bodySb.append(I18n.t(S.setsec_audio_pref_device,
                AudioOutputController.devicePrimaryLabel(res.matchedDevice)));
        } else {
            bodySb.append(I18n.t(S.setsec_audio_pref_offline,
                AudioOutputController.savedPreferenceDisplayLabel(pref)));
        }
        if (hasActive) {
            bodySb.append('\n');
            bodySb.append(!actualLabel.isEmpty()
                ? I18n.t(S.audio_status_playing_on, actualLabel)
                : I18n.t(S.setsec_audio_playing_system));
        }
        TextView bodyTv = UiKit.text(this, bodySb.toString(), 13f, p.textSecondary, UiKit.SANS);
        bodyTv.setPadding(0, dp(6), 0, 0);
        statusCard.addView(bodyTv);

        int warnBg = p.dark ? 0xFF3A250B : 0xFFFEF3C7;
        int warnFg = p.dark ? 0xFFFDE68A : 0xFF92400E;
        if (isOverridden) {
            String reqLabel = (res.matchedDevice != null)
                ? AudioOutputController.devicePrimaryLabel(res.matchedDevice)
                : AudioOutputController.savedPreferenceDisplayLabel(pref);
            String warnTxt = !actualLabel.isEmpty()
                ? I18n.t(S.setsec_audio_override_warn, reqLabel, actualLabel)
                : I18n.t(S.setsec_audio_override_warn_generic, reqLabel);
            TextView warnTv = UiKit.text(this, warnTxt, 12.5f, warnFg, UiKit.SANS_MED);
            warnTv.setBackground(UiKit.roundRect(this, warnBg, 12f));
            warnTv.setPadding(dp(12), dp(9), dp(12), dp(9));
            statusCard.addView(warnTv, UiKit.lpMatchWrap(this, 10, 0));
        } else if (isOffline) {
            TextView offTv = UiKit.text(this,
                I18n.t(S.setsec_audio_offline_note, AudioOutputController.savedPreferenceDisplayLabel(pref)),
                12.5f, warnFg, UiKit.SANS_MED);
            offTv.setBackground(UiKit.roundRect(this, warnBg, 12f));
            offTv.setPadding(dp(12), dp(9), dp(12), dp(9));
            statusCard.addView(offTv, UiKit.lpMatchWrap(this, 10, 0));
        }

        LinearLayout refreshBtn = UiKit.tonalButton(this, I18n.t(S.common_refresh), R.drawable.ic_refresh,
            p.surfaceMuted, p.textPrimary, p.surfacePressed);
        refreshBtn.setMinimumHeight(dp(34));
        refreshBtn.setPadding(dp(12), dp(6), dp(14), dp(6));
        refreshBtn.setOnClickListener(v -> {
            aoc.refreshNow(this);
            renderAudioSectionIfChanged();
        });
        statusCard.addView(refreshBtn, UiKit.lpWrap(this, 0, 12, 0, 0));
        page.col.addView(statusCard, UiKit.lpMatchWrap(this, 6, 0));

        /* 2. Output Device Card */
        page.col.addView(UiKit.sectionHeader(this, p, I18n.t(S.setsec_audio_sec_devices)));
        LinearLayout devCard = UiKit.groupedCard(this, p);
        boolean autoSelected = pref == null || pref.isAuto();
        devCard.addView(UiKit.optionRow(this, p, I18n.t(S.audio_auto_title),
            I18n.t(S.audio_auto_sub), autoSelected, () -> {
                if (!autoSelected) {
                    aoc.selectAuto(this);
                    Toast.makeText(this, I18n.t(S.audio_toast_switched, I18n.t(S.audio_auto_title)),
                        Toast.LENGTH_SHORT).show();
                    renderAudioSectionIfChanged();
                }
            }));

        if (devices == null || devices.isEmpty()) {
            devCard.addView(UiKit.hairline(this, p, 18));
            devCard.addView(UiKit.settingsRow(this, p, I18n.t(S.setsec_audio_empty_title),
                I18n.t(S.setsec_audio_empty_sub), null, null));
        } else {
            for (AudioOutputLogic.DeviceSpec d : devices) {
                devCard.addView(UiKit.hairline(this, p, 18));
                final String primary = AudioOutputController.devicePrimaryLabel(d);
                final String catSub = AudioOutputController.deviceSubtitle(d);
                boolean isSelected = !autoSelected && res != null && res.matchedDevice != null
                    && res.matchedDevice.id == d.id;
                boolean isLive = hasActive && res.actualDevice != null && res.actualDevice.id == d.id;
                LinearLayout row = UiKit.optionRow(this, p, primary, catSub, isSelected, () -> {
                    if (!isSelected) {
                        aoc.selectDevice(this, d);
                        Toast.makeText(this, I18n.t(S.audio_toast_switched, primary),
                            Toast.LENGTH_SHORT).show();
                        renderAudioSectionIfChanged();
                    }
                });
                if (isLive) {
                    LinearLayout livePill = UiKit.pill(this, I18n.t(S.audio_badge_live),
                        p.greenPill, p.greenPillText, 0, 20, 10.5f, 999f);
                    LinearLayout.LayoutParams lplp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                    if (isSelected && row.getChildCount() >= 2) {
                        lplp.setMarginEnd(dp(8));
                        row.addView(livePill, 1, lplp);
                    } else {
                        row.addView(livePill, lplp);
                    }
                }
                devCard.addView(row);
            }
        }
        page.col.addView(devCard, UiKit.lpMatchWrap(this, 0, 0));

        /* 3. Footer Note */
        page.col.addView(footerNote(I18n.t(S.setsec_audio_footer)));
    }

    /* ======================== 5. NETWORK & PROXY ======================== */

    private void renderNetwork() {
        page.setTitle(I18n.t(S.main_set_network));
        page.setSubtitle(I18n.t(S.setsec_net_sub));

        /* HTTP Proxy */
        page.col.addView(UiKit.sectionHeader(this, p, I18n.t(S.setsec_net_sec_proxy)));
        LinearLayout modeCard = UiKit.groupedCard(this, p);
        modeCard.addView(UiKit.optionRow(this, p, I18n.t(S.setsec_net_proxy_sys_title),
            I18n.t(S.setsec_net_proxy_sys_sub), !proxyCustomMode, () -> {
                if (proxyCustomMode || !Distro.getProxy(this).isEmpty()) {
                    proxyCustomMode = false;
                    Distro.setProxy(this, "");
                    syncAllAsync();
                    Toast.makeText(this, I18n.t(S.setsec_net_proxy_sys_toast), Toast.LENGTH_SHORT).show();
                    render();
                }
            }));
        modeCard.addView(UiKit.hairline(this, p, 18));
        String savedProxy = Distro.getProxy(this);
        modeCard.addView(UiKit.optionRow(this, p, I18n.t(S.setsec_net_proxy_custom_title),
            savedProxy.isEmpty() ? I18n.t(S.setsec_net_proxy_custom_sub) : I18n.t(S.setsec_net_proxy_active, savedProxy),
            proxyCustomMode, () -> {
                if (!proxyCustomMode) {
                    proxyCustomMode = true;
                    render();
                }
            }));
        page.col.addView(modeCard, UiKit.lpMatchWrap(this, 0, 0));

        if (proxyCustomMode) {
            LinearLayout proxyCard = surfaceCard();
            UiKit.InputField proxyField = UiKit.inputField(this, p, I18n.t(S.setsec_net_proxy_label),
                I18n.t(S.setsec_net_proxy_hint), proxyDraft, false);
            proxyField.edit.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
            proxyField.edit.addTextChangedListener(new TextWatcher() {
                @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
                @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
                @Override public void afterTextChanged(Editable s) {
                    proxyDraft = s != null ? s.toString() : "";
                    String t = proxyDraft.trim();
                    if (!t.isEmpty() && (t.contains(" ") || t.contains("\t")
                            || (t.contains("://") && !t.toLowerCase(java.util.Locale.US).startsWith("http://")
                                && !t.toLowerCase(java.util.Locale.US).startsWith("https://")))) {
                        proxyField.setError(I18n.t(S.setsec_net_proxy_err_scheme));
                    }
                }
            });
            proxyCard.addView(proxyField.root, UiKit.lpMatchWrap(this, 0, 0));

            LinearLayout btns = buttonRow();
            LinearLayout saveBtn = UiKit.tonalButton(this, I18n.t(S.setsec_net_proxy_save), 0, p.accentSoft, p.accentText, p.accentPressed);
            saveBtn.setOnClickListener(v -> {
                String raw = proxyField.getTrimmed();
                if (raw.isEmpty()) {
                    proxyDraft = "";
                    proxyCustomMode = false;
                    Distro.setProxy(this, "");
                    syncAllAsync();
                    Toast.makeText(this, I18n.t(S.setsec_net_proxy_cleared_sys), Toast.LENGTH_SHORT).show();
                    render();
                    return;
                }
                String norm = DesktopLogic.normalizeProxySpec(raw);
                if (norm == null) {
                    proxyField.setError(I18n.t(S.setsec_net_proxy_err_fmt));
                    return;
                }
                proxyDraft = norm;
                Distro.setProxy(this, norm);
                syncAllAsync();
                Toast.makeText(this, I18n.t(S.setsec_net_proxy_saved, norm), Toast.LENGTH_SHORT).show();
                render();
            });
            LinearLayout clearBtn = UiKit.tonalButton(this, I18n.t(S.common_clear), 0, p.surfaceMuted, p.textSecondary, p.surfacePressed);
            clearBtn.setOnClickListener(v -> {
                proxyDraft = "";
                proxyCustomMode = false;
                Distro.setProxy(this, "");
                syncAllAsync();
                Toast.makeText(this, I18n.t(S.setsec_net_proxy_cleared), Toast.LENGTH_SHORT).show();
                render();
            });
            btns.addView(saveBtn);
            btns.addView(clearBtn, UiKit.lpWrap(this, 8, 0, 0, 0));
            proxyCard.addView(btns, UiKit.lpMatchWrap(this, 12, 0));
            page.col.addView(proxyCard, UiKit.lpMatchWrap(this, 10, 0));
        }

        /* GitHub Mirror Mode (Auto / Direct / Custom) */
        page.col.addView(UiKit.sectionHeader(this, p, I18n.t(S.setsec_net_sec_gh)));
        String savedCustomMirror = Distro.getGithubCustomMirror(this);
        boolean isGhAuto = GithubMirrorPolicy.GH_MIRROR_MODE_AUTO.equals(mirrorModeDraft);
        boolean isGhDirect = GithubMirrorPolicy.GH_MIRROR_MODE_DIRECT.equals(mirrorModeDraft);
        boolean isGhCustom = GithubMirrorPolicy.GH_MIRROR_MODE_CUSTOM.equals(mirrorModeDraft);

        LinearLayout ghModeCard = UiKit.groupedCard(this, p);
        ghModeCard.addView(UiKit.optionRow(this, p, I18n.t(S.setsec_net_gh_auto_title),
            I18n.t(S.setsec_net_gh_auto_sub), isGhAuto, () -> {
                if (!isGhAuto || !GithubMirrorPolicy.GH_MIRROR_MODE_AUTO.equals(Distro.getGithubMirrorMode(this))) {
                    mirrorModeDraft = GithubMirrorPolicy.GH_MIRROR_MODE_AUTO;
                    Distro.setGithubMirrorConfig(this, GithubMirrorPolicy.GH_MIRROR_MODE_AUTO, "");
                    Toast.makeText(this, I18n.t(S.setsec_net_gh_auto_toast), Toast.LENGTH_SHORT).show();
                    render();
                }
            }));
        ghModeCard.addView(UiKit.hairline(this, p, 18));
        ghModeCard.addView(UiKit.optionRow(this, p, I18n.t(S.setsec_net_gh_direct_title),
            I18n.t(S.setsec_net_gh_direct_sub), isGhDirect, () -> {
                if (!isGhDirect || !GithubMirrorPolicy.GH_MIRROR_MODE_DIRECT.equals(Distro.getGithubMirrorMode(this))) {
                    mirrorModeDraft = GithubMirrorPolicy.GH_MIRROR_MODE_DIRECT;
                    Distro.setGithubMirrorConfig(this, GithubMirrorPolicy.GH_MIRROR_MODE_DIRECT, "");
                    Toast.makeText(this, I18n.t(S.setsec_net_gh_direct_toast), Toast.LENGTH_SHORT).show();
                    render();
                }
            }));
        ghModeCard.addView(UiKit.hairline(this, p, 18));
        ghModeCard.addView(UiKit.optionRow(this, p, I18n.t(S.setsec_net_gh_custom_title),
            (isGhCustom && !savedCustomMirror.isEmpty())
                ? I18n.t(S.setsec_net_proxy_active, savedCustomMirror)
                : I18n.t(S.setsec_net_gh_custom_sub),
            isGhCustom, () -> {
                if (!isGhCustom) {
                    mirrorModeDraft = GithubMirrorPolicy.GH_MIRROR_MODE_CUSTOM;
                    render();
                }
            }));
        page.col.addView(ghModeCard, UiKit.lpMatchWrap(this, 0, 0));

        if (isGhCustom) {
            LinearLayout mirrorCard = surfaceCard();
            UiKit.InputField mirrorField = UiKit.inputField(this, p, I18n.t(S.setsec_net_gh_label),
                I18n.t(S.setsec_net_gh_hint), mirrorDraft, false);
            mirrorField.edit.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
            watchDraft(mirrorField, v -> mirrorDraft = v);
            mirrorCard.addView(mirrorField.root, UiKit.lpMatchWrap(this, 0, 0));

            LinearLayout mBtns = buttonRow();
            LinearLayout mSave = UiKit.tonalButton(this, I18n.t(S.common_save), 0, p.accentSoft, p.accentText, p.accentPressed);
            mSave.setOnClickListener(v -> {
                String raw = mirrorField.getTrimmed();
                if (raw.isEmpty()) {
                    mirrorDraft = "";
                    mirrorModeDraft = GithubMirrorPolicy.GH_MIRROR_MODE_DIRECT;
                    Distro.setGithubMirrorConfig(this, GithubMirrorPolicy.GH_MIRROR_MODE_DIRECT, "");
                    Toast.makeText(this, I18n.t(S.setsec_net_gh_direct_toast), Toast.LENGTH_SHORT).show();
                    render();
                    return;
                }
                String norm = MirrorLogic.normalizeUrl(raw);
                if (norm.isEmpty()) {
                    mirrorField.setError(I18n.t(S.setsec_net_gh_err));
                    return;
                }
                mirrorDraft = norm;
                mirrorModeDraft = GithubMirrorPolicy.GH_MIRROR_MODE_CUSTOM;
                Distro.setGithubMirrorConfig(this, GithubMirrorPolicy.GH_MIRROR_MODE_CUSTOM, norm);
                Toast.makeText(this, I18n.t(S.setsec_net_gh_saved), Toast.LENGTH_SHORT).show();
                render();
            });
            LinearLayout mReset = UiKit.tonalButton(this, I18n.t(S.common_reset_default), 0, p.surfaceMuted, p.textSecondary, p.surfacePressed);
            mReset.setOnClickListener(v -> {
                mirrorDraft = "";
                mirrorModeDraft = GithubMirrorPolicy.GH_MIRROR_MODE_AUTO;
                Distro.setGithubMirrorConfig(this, GithubMirrorPolicy.GH_MIRROR_MODE_AUTO, "");
                Toast.makeText(this, I18n.t(S.setsec_net_gh_auto_toast), Toast.LENGTH_SHORT).show();
                render();
            });
            mBtns.addView(mSave);
            mBtns.addView(mReset, UiKit.lpWrap(this, 8, 0, 0, 0));
            mirrorCard.addView(mBtns, UiKit.lpMatchWrap(this, 12, 0));
            page.col.addView(mirrorCard, UiKit.lpMatchWrap(this, 10, 0));
        }

        page.col.addView(footerNote(I18n.t(S.setsec_net_footer)));
    }

    /* ======================== 6. LOCALE (LANG) ======================== */

    private void renderLang() {
        page.setTitle(I18n.t(S.main_set_lang));
        page.setSubtitle(I18n.t(S.setsec_lang_sub));

        String cur = Distro.getLang(this);
        boolean isDefault = !langCustomMode && (cur.isEmpty() || DesktopLogic.DEFAULT_LANG.equals(cur));
        boolean isZh = !langCustomMode && "zh_CN.UTF-8".equals(cur);
        boolean isPosix = !langCustomMode && DesktopLogic.FALLBACK_LANG.equals(cur);
        boolean isCustom = langCustomMode || (!cur.isEmpty() && !"zh_CN.UTF-8".equals(cur)
            && !DesktopLogic.DEFAULT_LANG.equals(cur) && !DesktopLogic.FALLBACK_LANG.equals(cur));

        LinearLayout card = UiKit.groupedCard(this, p);
        card.addView(UiKit.optionRow(this, p, I18n.t(S.setsec_lang_def_title, DesktopLogic.DEFAULT_LANG),
            I18n.t(S.setsec_lang_def_sub), isDefault, () -> applyLangPreset("")));
        card.addView(UiKit.hairline(this, p, 18));
        card.addView(UiKit.optionRow(this, p, I18n.t(S.setsec_lang_zh_title),
            I18n.t(S.setsec_lang_zh_sub), isZh, () -> applyLangPreset("zh_CN.UTF-8")));
        card.addView(UiKit.hairline(this, p, 18));
        card.addView(UiKit.optionRow(this, p, I18n.t(S.setsec_lang_c_title),
            I18n.t(S.setsec_lang_c_sub), isPosix, () -> applyLangPreset(DesktopLogic.FALLBACK_LANG)));
        card.addView(UiKit.hairline(this, p, 18));
        String customSub = (!cur.isEmpty() && !"zh_CN.UTF-8".equals(cur)
                && !DesktopLogic.DEFAULT_LANG.equals(cur) && !DesktopLogic.FALLBACK_LANG.equals(cur))
            ? I18n.t(S.setsec_lang_cur, cur)
            : I18n.t(S.setsec_lang_custom_sub);
        card.addView(UiKit.optionRow(this, p, I18n.t(S.common_custom), customSub, isCustom, () -> {
            if (!langCustomMode) {
                langCustomMode = true;
                render();
            }
        }));
        page.col.addView(card, UiKit.lpMatchWrap(this, 6, 0));

        if (isCustom) {
            LinearLayout customCard = surfaceCard();
            UiKit.InputField field = UiKit.inputField(this, p, I18n.t(S.setsec_lang_custom_label),
                I18n.t(S.setsec_lang_custom_hint), langDraft, false);
            field.setMonospace();
            watchDraft(field, v -> langDraft = v);
            customCard.addView(field.root, UiKit.lpMatchWrap(this, 0, 0));

            LinearLayout btns = buttonRow();
            LinearLayout saveBtn = UiKit.tonalButton(this, I18n.t(S.common_save), 0, p.accentSoft, p.accentText, p.accentPressed);
            saveBtn.setOnClickListener(v -> {
                String raw = field.getTrimmed();
                if (raw.isEmpty()) {
                    applyLangPreset("");
                    return;
                }
                String clean = DesktopLogic.sanitizeLang(raw);
                if (clean.isEmpty()) {
                    field.setError(I18n.t(S.setsec_lang_err_fmt));
                    return;
                }
                langDraft = clean;
                langCustomMode = !"zh_CN.UTF-8".equals(clean)
                    && !DesktopLogic.DEFAULT_LANG.equals(clean) && !DesktopLogic.FALLBACK_LANG.equals(clean);
                Distro.setLang(this, clean);
                syncAllAsync();
                Toast.makeText(this, I18n.t(S.setsec_lang_saved, clean), Toast.LENGTH_SHORT).show();
                render();
            });
            LinearLayout resetBtn = UiKit.tonalButton(this, I18n.t(S.common_reset_default), 0, p.surfaceMuted, p.textSecondary, p.surfacePressed);
            resetBtn.setOnClickListener(v -> applyLangPreset(""));
            btns.addView(saveBtn);
            btns.addView(resetBtn, UiKit.lpWrap(this, 8, 0, 0, 0));
            customCard.addView(btns, UiKit.lpMatchWrap(this, 12, 0));
            page.col.addView(customCard, UiKit.lpMatchWrap(this, 10, 0));
        }

        page.col.addView(footerNote(I18n.t(S.setsec_lang_footer)));
    }

    private void applyLangPreset(String val) {
        langCustomMode = false;
        langDraft = val;
        Distro.setLang(this, val);
        syncAllAsync();
        Toast.makeText(this, val.isEmpty()
            ? I18n.t(S.setsec_lang_preset_def, DesktopLogic.DEFAULT_LANG)
            : I18n.t(S.setsec_lang_preset_val, val),
            Toast.LENGTH_SHORT).show();
        render();
    }

    /* ======================== 7. BIND MOUNTS ======================== */

    private Instance currentInstance() {
        return (instanceId != null && !instanceId.isEmpty()) ? InstanceStore.find(this, instanceId) : null;
    }

    private String readEffectiveBindsRaw() {
        Instance inst = currentInstance();
        if (inst != null && inst.binds != null) return inst.binds;
        return Distro.getBindsRaw(this);
    }

    private void persistBindsRaw(String raw, boolean resetToInheritForInstance) {
        Instance inst = currentInstance();
        if (inst != null) {
            inst.binds = resetToInheritForInstance ? null : raw;
            InstanceStore.save(this);
            Context app = getApplicationContext();
            Thread t = new Thread(() -> Distro.syncRuntimeConfig(app, inst), "SyncBinds");
            t.setDaemon(true);
            t.start();
        } else {
            Distro.setBindsRaw(this, raw);
            syncAllAsync();
        }
    }

    private void renderBinds() {
        Instance inst = currentInstance();
        if (instanceId != null && !instanceId.isEmpty() && inst == null) {
            finish();
            return;
        }
        page.setTitle(inst != null ? I18n.t(S.setsec_binds_inst_title) : I18n.t(S.main_set_binds));
        page.setSubtitle(inst != null
            ? I18n.t(S.setsec_binds_inst_sub, inst.name)
            : I18n.t(S.setsec_binds_global_sub));

        String extRoot = Environment.getExternalStorageDirectory().getAbsolutePath();
        String effectiveRaw = readEffectiveBindsRaw();
        String[] parsed = Distro.parseBinds(effectiveRaw);
        boolean granted = Distro.hasAllFilesAccess(this);
        boolean usesExt = DesktopLogic.usesExternalStorageBind(parsed, extRoot);

        /* Storage permission guide card */
        if (!granted && usesExt) {
            LinearLayout permCard = surfaceCard();
            LinearLayout head = new LinearLayout(this);
            head.setOrientation(LinearLayout.HORIZONTAL);
            head.setGravity(Gravity.CENTER_VERTICAL);
            head.addView(UiKit.text(this, I18n.t(S.main_storage_guide_title), 15f, p.textPrimary, UiKit.SANS_BOLD),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            head.addView(UiKit.pill(this, I18n.t(S.main_not_granted), p.accentSoft, p.accentText, 0, 22, 11f, 999f));
            permCard.addView(head);

            TextView msg = UiKit.text(this, I18n.t(S.setsec_binds_perm_msg),
                12.5f, p.textSecondary, UiKit.SANS);
            msg.setPadding(0, dp(6), 0, dp(12));
            permCard.addView(msg);

            LinearLayout go = UiKit.tonalButton(this, I18n.t(S.main_go_enable), R.drawable.ic_shield,
                p.accentSoft, p.accentText, p.accentPressed);
            go.setOnClickListener(v -> {
                pendingStorageCheck = true;
                Distro.openAllFilesAccessSettings(this, REQ_STORAGE);
            });
            permCard.addView(go, UiKit.lpWrap(this, 0, 0, 0, 0));
            page.col.addView(permCard, UiKit.lpMatchWrap(this, 6, 6));
        }

        if (inst != null && inst.binds == null && !bindsRawMode) {
            TextView inh = UiKit.text(this, I18n.t(S.setsec_binds_inherit_banner),
                12.5f, p.accentText, UiKit.SANS_MED);
            inh.setBackground(UiKit.roundRect(this, p.accentSoft, 12f));
            inh.setPadding(dp(14), dp(10), dp(14), dp(10));
            page.col.addView(inh, UiKit.lpMatchWrap(this, 6, 4));
        }

        if (bindsRawMode) {
            renderBindsRawEditor(inst);
            return;
        }

        List<DesktopLogic.BindEntry> entries = DesktopLogic.parseBindEntries(effectiveRaw);
        page.col.addView(UiKit.sectionHeader(this, p,
            entries.isEmpty() ? I18n.t(S.setsec_binds_sec_list) : I18n.t(S.setsec_binds_sec_list_count, entries.size())));

        LinearLayout listCard = UiKit.groupedCard(this, p);
        if (entries.isEmpty()) {
            listCard.addView(UiKit.settingsRow(this, p, I18n.t(S.setsec_binds_empty_title),
                I18n.t(S.setsec_binds_empty_sub), null, null));
        } else {
            for (int i = 0; i < entries.size(); i++) {
                if (i > 0) listCard.addView(UiKit.hairline(this, p, 18));
                final int idx = i;
                DesktopLogic.BindEntry e = entries.get(i);
                String pair = e.host + ":" + e.guest;
                String sub = null;
                if (!granted && DesktopLogic.usesExternalStorageBind(new String[]{ pair }, extRoot)) {
                    sub = I18n.t(S.setsec_binds_ext_need_perm);
                } else if (Distro.DEFAULT_FONTS_BIND.equals(pair)) {
                    sub = I18n.t(S.setsec_binds_fonts_rec);
                }
                ImageView rm = UiKit.iconButton(this, p, R.drawable.ic_close, p.textSecondary, I18n.t(S.setsec_binds_delete_cd));
                rm.setLayoutParams(new LinearLayout.LayoutParams(dp(36), dp(36)));
                rm.setPadding(dp(8), dp(8), dp(8), dp(8));
                rm.setOnClickListener(v -> {
                    entries.remove(idx);
                    String next = DesktopLogic.formatBindEntries(entries);
                    if (inst != null && next.isEmpty()) next = "# none";
                    persistBindsRaw(next, false);
                    render();
                });
                LinearLayout row = UiKit.settingsRow(this, p, e.host + "  →  " + e.guest, sub, rm, null);
                TextView titleTv = (TextView) ((LinearLayout) row.getChildAt(0)).getChildAt(0);
                titleTv.setTextSize(14f);
                listCard.addView(row);
            }
        }
        page.col.addView(listCard, UiKit.lpMatchWrap(this, 0, 0));

        /* Quick presets */
        page.col.addView(UiKit.sectionHeader(this, p, I18n.t(S.setsec_binds_sec_presets)));
        HorizontalScrollView presetScroll = new HorizontalScrollView(this);
        presetScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout presetRow = new LinearLayout(this);
        presetRow.setOrientation(LinearLayout.HORIZONTAL);
        presetRow.setPadding(dp(2), dp(2), dp(2), dp(2));
        String[][] presets = {
            { I18n.t(S.setsec_binds_preset_sdcard), extRoot, "/mnt/sdcard" },
            { "Downloads → /mnt/downloads", extRoot + "/Download", "/mnt/downloads" },
            { I18n.t(S.setsec_binds_preset_fonts), "/system/fonts", "/usr/share/fonts/android" }
        };
        for (int i = 0; i < presets.length; i++) {
            String label = presets[i][0];
            String host = presets[i][1];
            String guest = presets[i][2];
            boolean exists = DesktopLogic.containsBind(entries, host, guest);
            LinearLayout chip = UiKit.tonalButton(this, label, exists ? R.drawable.ic_check : R.drawable.ic_add,
                exists ? p.surfaceMuted : p.accentSoft,
                exists ? p.textTertiary : p.accentText,
                exists ? p.surfacePressed : p.accentPressed);
            chip.setOnClickListener(v -> {
                if (exists) {
                    Toast.makeText(this, I18n.t(S.setsec_binds_exists_toast), Toast.LENGTH_SHORT).show();
                    return;
                }
                if (entries.size() >= DesktopLogic.MAX_USER_BINDS) {
                    Toast.makeText(this, I18n.t(S.setsec_binds_max_toast, DesktopLogic.MAX_USER_BINDS), Toast.LENGTH_SHORT).show();
                    return;
                }
                entries.add(new DesktopLogic.BindEntry(host, guest));
                persistBindsRaw(DesktopLogic.formatBindEntries(entries), false);
                Toast.makeText(this, I18n.t(S.setsec_binds_added_guest, guest), Toast.LENGTH_SHORT).show();
                render();
            });
            presetRow.addView(chip, UiKit.lpWrap(this, i > 0 ? 8 : 0, 0, 0, 0));
        }
        presetScroll.addView(presetRow);
        page.col.addView(presetScroll, UiKit.lpMatchWrap(this, 0, 0));

        /* Manual add form */
        page.col.addView(UiKit.sectionHeader(this, p, I18n.t(S.setsec_binds_sec_manual)));
        LinearLayout addCard = surfaceCard();
        UiKit.InputField hostField = UiKit.inputField(this, p, I18n.t(S.setsec_binds_host_label),
            extRoot + "/Documents", bindHostDraft, false);
        hostField.setMonospace();
        watchDraft(hostField, v -> bindHostDraft = v);
        addCard.addView(hostField.root, UiKit.lpMatchWrap(this, 0, 0));

        UiKit.InputField guestField = UiKit.inputField(this, p, I18n.t(S.setsec_binds_guest_label),
            "/mnt/documents", bindGuestDraft, false);
        guestField.setMonospace();
        watchDraft(guestField, v -> bindGuestDraft = v);
        addCard.addView(guestField.root, UiKit.lpMatchWrap(this, 12, 0));

        LinearLayout addBtn = UiKit.tonalButton(this, I18n.t(S.setsec_binds_add_btn), R.drawable.ic_add,
            p.accentSoft, p.accentText, p.accentPressed);
        addBtn.setOnClickListener(v -> {
            String host = hostField.getTrimmed();
            String guest = guestField.getTrimmed();
            DesktopLogic.BindValidationError err = DesktopLogic.validateBindPairDetailed(host, guest);
            if (err != null) {
                if (err.hostField) hostField.setError(err.message);
                else guestField.setError(err.message);
                return;
            }
            if (DesktopLogic.containsBind(entries, host, guest)) {
                guestField.setError(I18n.t(S.setsec_binds_dup_err));
                return;
            }
            if (entries.size() >= DesktopLogic.MAX_USER_BINDS) {
                guestField.setError(I18n.t(S.setsec_binds_max_toast, DesktopLogic.MAX_USER_BINDS));
                return;
            }
            entries.add(new DesktopLogic.BindEntry(host, guest));
            bindHostDraft = "";
            bindGuestDraft = "";
            persistBindsRaw(DesktopLogic.formatBindEntries(entries), false);
            Toast.makeText(this, I18n.t(S.setsec_binds_added_toast), Toast.LENGTH_SHORT).show();
            render();
        });
        addCard.addView(addBtn, UiKit.lpWrap(this, 0, 14, 0, 0));
        page.col.addView(addCard, UiKit.lpMatchWrap(this, 0, 0));

        /* Bottom utility row: Raw text & Reset default */
        LinearLayout utilRow = buttonRow();
        LinearLayout rawBtn = UiKit.tonalButton(this, I18n.t(S.setsec_binds_raw_btn), 0, p.surface, p.textPrimary, p.surfacePressed);
        rawBtn.setOnClickListener(v -> {
            bindsRawDraft = inst != null ? (inst.binds != null ? inst.binds : "") : Distro.getBindsRaw(this);
            bindsRawMode = true;
            render();
        });
        LinearLayout resetBtn = UiKit.tonalButton(this,
            inst != null ? I18n.t(S.setsec_binds_reset_global) : I18n.t(S.common_reset_default),
            0, p.surfaceMuted, p.textSecondary, p.surfacePressed);
        resetBtn.setOnClickListener(v -> {
            if (inst != null) {
                persistBindsRaw(null, true);
                Toast.makeText(this, I18n.t(S.setsec_binds_reset_global_toast), Toast.LENGTH_SHORT).show();
            } else {
                persistBindsRaw(Distro.defaultBinds(), false);
                Toast.makeText(this, I18n.t(S.setsec_binds_reset_def_toast), Toast.LENGTH_SHORT).show();
            }
            render();
        });
        utilRow.addView(rawBtn);
        utilRow.addView(resetBtn, UiKit.lpWrap(this, 8, 0, 0, 0));
        page.col.addView(utilRow, UiKit.lpMatchWrap(this, 16, 0));

        page.col.addView(footerNote(I18n.t(S.setsec_binds_footer, DesktopLogic.MAX_USER_BINDS)));
    }

    private void renderBindsRawEditor(Instance inst) {
        page.col.addView(UiKit.sectionHeader(this, p, I18n.t(S.setsec_binds_raw_btn)));
        LinearLayout rawCard = surfaceCard();
        String label = inst != null
            ? I18n.t(S.setsec_binds_raw_label_inst)
            : I18n.t(S.setsec_binds_raw_label_global);
        UiKit.InputField rawField = UiKit.inputField(this, p, label, Distro.defaultBinds(), bindsRawDraft, true);
        rawField.setMonospace();
        rawField.edit.setMinLines(5);
        watchDraft(rawField, v -> bindsRawDraft = v);
        rawCard.addView(rawField.root, UiKit.lpMatchWrap(this, 0, 0));

        LinearLayout btns = buttonRow();
        LinearLayout saveBtn = UiKit.tonalButton(this, I18n.t(S.common_save), 0, p.accentSoft, p.accentText, p.accentPressed);
        saveBtn.setOnClickListener(v -> {
            String raw = rawField.getText();
            bindsRawDraft = raw;
            if (inst != null && raw.trim().isEmpty()) {
                persistBindsRaw(null, true);
            } else {
                persistBindsRaw(raw, false);
            }
            bindsRawMode = false;
            Toast.makeText(this, I18n.t(S.setsec_binds_saved_toast), Toast.LENGTH_SHORT).show();
            render();
        });
        LinearLayout backListBtn = UiKit.tonalButton(this, I18n.t(S.setsec_binds_list_view), 0, p.surfaceMuted, p.textPrimary, p.surfacePressed);
        backListBtn.setOnClickListener(v -> {
            bindsRawMode = false;
            render();
        });
        LinearLayout resetBtn = UiKit.tonalButton(this,
            inst != null ? I18n.t(S.common_follow_global) : I18n.t(S.common_reset_default),
            0, p.surfaceMuted, p.textSecondary, p.surfacePressed);
        resetBtn.setOnClickListener(v -> {
            String def = inst != null ? "" : Distro.defaultBinds();
            bindsRawDraft = def;
            rawField.setText(def);
        });
        btns.addView(saveBtn);
        btns.addView(backListBtn, UiKit.lpWrap(this, 8, 0, 0, 0));
        btns.addView(resetBtn, UiKit.lpWrap(this, 8, 0, 0, 0));
        rawCard.addView(btns, UiKit.lpMatchWrap(this, 12, 0));
        page.col.addView(rawCard, UiKit.lpMatchWrap(this, 0, 0));
    }

    /* ======================== 8. VULKAN ICD JSON ======================== */

    private void renderVkIcd() {
        page.setTitle(I18n.t(S.main_set_vk_icd));
        page.setSubtitle(I18n.t(S.setsec_vk_sub));

        String saved = Distro.getVkIcd(this);
        LinearLayout modeCard = UiKit.groupedCard(this, p);
        modeCard.addView(UiKit.optionRow(this, p, I18n.t(S.setsec_vk_auto_title),
            I18n.t(S.setsec_vk_auto_sub, Distro.DEFAULT_VK_ICD, Distro.FALLBACK_VK_ICD),
            !vkCustomMode, () -> {
                if (vkCustomMode || !saved.isEmpty()) {
                    vkCustomMode = false;
                    Distro.setVkIcd(this, "");
                    syncAllAsync();
                    Toast.makeText(this, I18n.t(S.setsec_vk_auto_toast), Toast.LENGTH_SHORT).show();
                    render();
                }
            }));
        modeCard.addView(UiKit.hairline(this, p, 18));
        modeCard.addView(UiKit.optionRow(this, p, I18n.t(S.setsec_vk_custom_title),
            saved.isEmpty() ? I18n.t(S.setsec_vk_custom_sub) : I18n.t(S.setsec_lang_cur, saved),
            vkCustomMode, () -> {
                if (!vkCustomMode) {
                    vkCustomMode = true;
                    render();
                }
            }));
        page.col.addView(modeCard, UiKit.lpMatchWrap(this, 6, 0));

        if (vkCustomMode) {
            LinearLayout inputCard = surfaceCard();
            UiKit.InputField field = UiKit.inputField(this, p, I18n.t(S.setsec_vk_input_label),
                Distro.DEFAULT_VK_ICD, vkDraft, false);
            field.setMonospace();
            watchDraft(field, v -> vkDraft = v);
            inputCard.addView(field.root, UiKit.lpMatchWrap(this, 0, 0));

            LinearLayout btns = buttonRow();
            LinearLayout saveBtn = UiKit.tonalButton(this, I18n.t(S.common_save), 0, p.accentSoft, p.accentText, p.accentPressed);
            saveBtn.setOnClickListener(v -> {
                String raw = field.getTrimmed();
                if (raw.isEmpty()) {
                    vkDraft = "";
                    vkCustomMode = false;
                    Distro.setVkIcd(this, "");
                    syncAllAsync();
                    Toast.makeText(this, I18n.t(S.setsec_vk_auto_toast), Toast.LENGTH_SHORT).show();
                    render();
                    return;
                }
                String norm = DesktopLogic.normalizeVkIcdSpec(raw);
                if (norm == null) {
                    field.setError(I18n.t(S.setsec_vk_err_path));
                    return;
                }
                vkDraft = norm;
                Distro.setVkIcd(this, norm);
                syncAllAsync();
                Toast.makeText(this, I18n.t(S.setsec_vk_saved_toast), Toast.LENGTH_SHORT).show();
                render();
            });
            LinearLayout resetBtn = UiKit.tonalButton(this, I18n.t(S.setsec_vk_reset_auto), 0, p.surfaceMuted, p.textSecondary, p.surfacePressed);
            resetBtn.setOnClickListener(v -> {
                vkDraft = "";
                vkCustomMode = false;
                Distro.setVkIcd(this, "");
                syncAllAsync();
                Toast.makeText(this, I18n.t(S.setsec_vk_auto_toast), Toast.LENGTH_SHORT).show();
                render();
            });
            btns.addView(saveBtn);
            btns.addView(resetBtn, UiKit.lpWrap(this, 8, 0, 0, 0));
            inputCard.addView(btns, UiKit.lpMatchWrap(this, 12, 0));
            page.col.addView(inputCard, UiKit.lpMatchWrap(this, 10, 0));
        }

        page.col.addView(footerNote(I18n.t(S.setsec_vk_footer)));
    }

    /* ======================== 8b. PERFORMANCE HUD ======================== */

    private void renderHud() {
        page.setTitle(I18n.t(S.main_set_hud));
        page.setSubtitle(I18n.t(S.setsec_hud_sub));

        boolean enabled = Distro.isHudEnabled(this);
        LinearLayout toggleCard = UiKit.groupedCard(this, p);
        Switch hudSw = new Switch(this);
        hudSw.setChecked(enabled);
        hudSw.setOnCheckedChangeListener((b, on) -> {
            Distro.setHudEnabled(this, on);
            WaylandServer.refreshDisplaySettings();
            render();
        });
        toggleCard.addView(UiKit.settingsRow(this, p, I18n.t(S.setsec_hud_enable_title),
            I18n.t(S.setsec_hud_enable_sub), hudSw, v -> hudSw.toggle()));
        page.col.addView(toggleCard, UiKit.lpMatchWrap(this, 6, 0));

        page.col.addView(UiKit.sectionHeader(this, p, I18n.t(S.setsec_hud_sec_pos)));
        String curPos = Distro.getHudPosition(this);
        String[][] opts = {
            { HudLogic.POS_TOP_END, I18n.t(S.distro_hud_pos_top_end), I18n.t(S.setsec_hud_pos_top_end_sub) },
            { HudLogic.POS_TOP_START, I18n.t(S.distro_hud_pos_top_start), I18n.t(S.setsec_hud_pos_top_start_sub) }
        };
        LinearLayout posCard = UiKit.groupedCard(this, p);
        for (int i = 0; i < opts.length; i++) {
            if (i > 0) posCard.addView(UiKit.hairline(this, p, 18));
            String key = opts[i][0];
            posCard.addView(UiKit.optionRow(this, p, opts[i][1], opts[i][2], key.equals(curPos), () -> {
                if (!key.equals(curPos)) {
                    Distro.setHudPosition(this, key);
                    WaylandServer.refreshDisplaySettings();
                    render();
                }
            }));
        }
        page.col.addView(posCard, UiKit.lpMatchWrap(this, 0, 0));
        page.col.addView(footerNote(I18n.t(S.setsec_hud_footer)));
    }

    /* ======================== 9. STORAGE & CACHE ======================== */

    private void renderStorage() {
        page.setTitle(I18n.t(S.main_set_storage));
        page.setSubtitle(I18n.t(S.setsec_stor_sub));

        boolean bsCached = Distro.isBootstrapCached(this);
        File bsFile = Distro.cachedBootstrapTar(this);
        File nixDir = Distro.sharedNixDir(this);

        /* Top summary card */
        LinearLayout sumCard = UiKit.groupedCard(this, p);
        String bsSub = bsCached
            ? I18n.t(S.setsec_stor_bs_size, InstanceStore.formatBytes(bsFile.length()), bsFile.getName())
            : I18n.t(S.setsec_stor_bs_none);
        LinearLayout bsPill = UiKit.pill(this, bsCached ? I18n.t(S.setsec_stor_cached) : I18n.t(S.setsec_stor_uncached),
            bsCached ? p.greenPill : p.surfaceMuted,
            bsCached ? p.greenPillText : p.textSecondary, 0, 24, 11.5f, 999f);
        sumCard.addView(UiKit.settingsRow(this, p, I18n.t(S.setsec_stor_bs_title), bsSub, bsPill, null));

        sumCard.addView(UiKit.hairline(this, p, 18));

        long cachedNixBytes = Distro.getCachedSharedNixSize();
        String nixSub = nixDir.getAbsolutePath() + "\n" + (calculatingNix
            ? I18n.t(S.setsec_stor_calc_running)
            : (cachedNixBytes >= 0
                ? I18n.t(S.setsec_stor_calc_cur, InstanceStore.formatBytes(cachedNixBytes))
                : I18n.t(S.setsec_stor_calc_hint)));
        LinearLayout calcBtn = UiKit.tonalButton(this,
            calculatingNix ? I18n.t(S.setsec_stor_calc_btn_busy) : I18n.t(S.setsec_stor_calc_btn),
            0, calculatingNix ? p.surfaceMuted : p.accentSoft,
            calculatingNix ? p.textTertiary : p.accentText,
            calculatingNix ? p.surfacePressed : p.accentPressed);
        calcBtn.setMinimumHeight(dp(34));
        calcBtn.setPadding(dp(12), dp(6), dp(12), dp(6));
        calcBtn.setEnabled(!calculatingNix);
        calcBtn.setOnClickListener(v -> calculateSharedNixSizeAsync());
        sumCard.addView(UiKit.settingsRow(this, p, I18n.t(S.setsec_stor_nix_title), nixSub, calcBtn, null));
        page.col.addView(sumCard, UiKit.lpMatchWrap(this, 6, 0));

        /* Storage operations */
        page.col.addView(UiKit.sectionHeader(this, p, I18n.t(S.setsec_stor_sec_ops)));
        LinearLayout opCard = UiKit.groupedCard(this, p);
        opCard.addView(UiKit.settingsRow(this, p,
            bsCached ? I18n.t(S.setsec_stor_bs_redl) : I18n.t(S.setsec_stor_bs_dl),
            I18n.t(S.setsec_stor_bs_dl_sub, Distro.mirrorLabel(this)),
            UiKit.chevron(this, p), v -> downloadBootstrapCache()));

        if (bsCached) {
            opCard.addView(UiKit.hairline(this, p, 18));
            LinearLayout delRow = UiKit.settingsRow(this, p, I18n.t(S.setsec_stor_bs_del),
                I18n.t(S.setsec_stor_bs_del_sub, InstanceStore.formatBytes(bsFile.length())),
                null, v -> UiKit.styledConfirmDialog(this, p, I18n.t(S.setsec_stor_bs_del_title),
                    I18n.t(S.setsec_stor_bs_del_msg, bsFile.getName(), InstanceStore.formatBytes(bsFile.length())),
                    I18n.t(S.common_delete), true, () -> {
                        Distro.deleteBootstrapCache(this);
                        Toast.makeText(this, I18n.t(S.setsec_stor_bs_del_toast), Toast.LENGTH_SHORT).show();
                        render();
                    }));
            ((TextView) ((LinearLayout) delRow.getChildAt(0)).getChildAt(0)).setTextColor(p.danger);
            opCard.addView(delRow);
        }

        opCard.addView(UiKit.hairline(this, p, 18));
        LinearLayout gcRow = UiKit.settingsRow(this, p, I18n.t(S.setsec_stor_gc_title),
            I18n.t(S.setsec_stor_gc_sub),
            null, v -> runNixGc());
        ((TextView) ((LinearLayout) gcRow.getChildAt(0)).getChildAt(0)).setTextColor(p.danger);
        opCard.addView(gcRow);
        page.col.addView(opCard, UiKit.lpMatchWrap(this, 0, 0));

        page.col.addView(footerNote(I18n.t(S.setsec_stor_footer)));
    }

    private void calculateSharedNixSizeAsync() {
        if (calculatingNix) return;
        calculatingNix = true;
        render();
        Context app = getApplicationContext();
        Thread t = new Thread(() -> {
            long bytes = Distro.sharedNixSizeBytes(app);
            runOnUiThread(() -> {
                calculatingNix = false;
                Distro.setCachedSharedNixSize(bytes);
                if (!isFinishing() && !isDestroyed()) render();
            });
        }, "CalcNixSize");
        t.setDaemon(true);
        t.start();
    }

    private void downloadBootstrapCache() {
        runProgressTask(I18n.t(S.setsec_stor_dl_title), l -> {
            Distro.ensureBootstrapTar(getApplicationContext(), true, l);
            l.onStage(I18n.t(S.setsec_stor_dl_done), 100);
        }, () -> {
            Toast.makeText(this, I18n.t(S.setsec_stor_bs_updated), Toast.LENGTH_SHORT).show();
            render();
        });
    }

    private void runNixGc() {
        NixGcHelper.confirmAndRunGc(this, p, this::render);
    }

    private interface ProgressTask {
        void run(Distro.InstallListener listener) throws Exception;
    }

    private void runProgressTask(String title, ProgressTask task, Runnable onDone) {
        UiKit.ProgressDialog pd = UiKit.styledProgressDialog(this, p, title, I18n.t(S.common_preparing), null);
        activeProgress = pd;
        Thread t = new Thread(() -> {
            try {
                task.run((text, pct) -> runOnUiThread(() -> {
                    if (!isFinishing() && !isDestroyed() && pd.isShowing()) pd.update(text, pct);
                }));
                runOnUiThread(() -> {
                    if (activeProgress == pd) activeProgress = null;
                    pd.dismiss();
                    if (!isFinishing() && !isDestroyed() && onDone != null) onDone.run();
                });
            } catch (Throwable e) {
                runOnUiThread(() -> {
                    if (activeProgress == pd) activeProgress = null;
                    pd.dismiss();
                    if (!isFinishing() && !isDestroyed()) {
                        render();
                        ReliabilityUi.showOperationErrorDialog(this, p, I18n.t(S.setsec_op_failed), e, null);
                    }
                });
            }
        }, "SettingsStorageOp");
        t.setDaemon(true);
        t.start();
    }

    /* ======================== 10. ABOUT & SPONSOR ======================== */

    private void renderAbout() {
        page.setTitle(I18n.t(S.main_set_about));
        page.setSubtitle(I18n.t(S.setsec_about_sub, appVersionName(), getPackageName()));

        page.col.addView(UiKit.sectionHeader(this, p, I18n.t(S.setsec_about_sec_links)));
        LinearLayout linksCard = UiKit.groupedCard(this, p);
        linksCard.addView(aboutLinkRow(I18n.t(S.setsec_about_tg), URL_TELEGRAM));
        linksCard.addView(UiKit.hairline(this, p, 18));
        linksCard.addView(aboutLinkRow(I18n.t(S.setsec_about_gh), URL_GITHUB));
        page.col.addView(linksCard, UiKit.lpMatchWrap(this, 0, 0));

        page.col.addView(UiKit.sectionHeader(this, p, I18n.t(S.setsec_about_sec_support)));
        LinearLayout supportCard = UiKit.groupedCard(this, p);
        supportCard.addView(UiKit.settingsRow(this, p, I18n.t(S.setsec_about_sponsor),
            I18n.t(S.setsec_about_sponsor_sub),
            UiKit.chevron(this, p),
            v -> startActivity(SettingsSectionActivity.intent(this, SECTION_SPONSOR))));
        page.col.addView(supportCard, UiKit.lpMatchWrap(this, 0, 0));

        page.col.addView(footerNote(I18n.t(S.setsec_about_copy_note)));
    }

    private void renderSponsor() {
        page.setTitle(I18n.t(S.setsec_about_sponsor));
        page.setSubtitle(I18n.t(S.setsec_sponsor_sub));

        page.col.addView(UiKit.sectionHeader(this, p, I18n.t(S.setsec_sponsor_afdian_sec)));
        LinearLayout afdianCard = UiKit.groupedCard(this, p);
        afdianCard.addView(aboutLinkRow(I18n.t(S.setsec_sponsor_afdian_home), URL_AFDIAN));
        page.col.addView(afdianCard, UiKit.lpMatchWrap(this, 0, 0));

        page.col.addView(UiKit.sectionHeader(this, p, I18n.t(S.setsec_sponsor_qr_sec)));
        LinearLayout qrRow = new LinearLayout(this);
        qrRow.setOrientation(LinearLayout.HORIZONTAL);
        qrRow.setBaselineAligned(false);
        LinearLayout wechatCard = buildQrCard(I18n.t(S.setsec_sponsor_wechat), R.drawable.qr_wechat, null);
        LinearLayout alipayCard = buildQrCard(I18n.t(S.setsec_sponsor_alipay), R.drawable.qr_alipay, URL_ALIPAY_QR);
        LinearLayout.LayoutParams lp1 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        LinearLayout.LayoutParams lp2 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp2.setMarginStart(dp(12));
        qrRow.addView(wechatCard, lp1);
        qrRow.addView(alipayCard, lp2);
        page.col.addView(qrRow, UiKit.lpMatchWrap(this, 0, 0));

        page.col.addView(footerNote(I18n.t(S.setsec_sponsor_footer)));
    }

    private View aboutLinkRow(String title, String url) {
        View row = UiKit.settingsRow(this, p, title, url, UiKit.chevron(this, p), v -> openExternalUrl(url));
        row.setOnLongClickListener(v -> {
            copyLink(title, url);
            return true;
        });
        return row;
    }

    private LinearLayout buildQrCard(String label, int drawableRes, String directUrl) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setGravity(Gravity.CENTER_HORIZONTAL);
        card.setBackground(UiKit.rippleRound(this, p.surface, p.surfacePressed, 20f));
        card.setPadding(dp(14), dp(16), dp(14), dp(14));
        card.setClickable(true);
        card.setFocusable(true);

        /* Pure white quiet-zone pad keeps vector QR codes reliably scannable in dark mode. */
        LinearLayout pad = new LinearLayout(this);
        pad.setGravity(Gravity.CENTER);
        pad.setBackground(UiKit.roundRect(this, Color.WHITE, 14f));
        pad.setPadding(dp(10), dp(10), dp(10), dp(10));
        ImageView iv = new ImageView(this);
        iv.setImageResource(drawableRes);
        iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
        int colW = Math.min(dp(660), getResources().getDisplayMetrics().widthPixels) - dp(32);
        int qrPx = Math.min(dp(160), Math.max(dp(96), (colW - dp(12)) / 2 - dp(48)));
        pad.addView(iv, new LinearLayout.LayoutParams(qrPx, qrPx));
        card.addView(pad, UiKit.lpWrap(this, 0, 0, 0, 0));

        TextView titleTv = UiKit.text(this, label, 15f, p.textPrimary, UiKit.SANS_MED);
        titleTv.setGravity(Gravity.CENTER);
        titleTv.setPadding(0, dp(10), 0, 0);
        card.addView(titleTv, UiKit.lpWrap(this, 0, 0, 0, 0));

        TextView hintTv = UiKit.text(this, I18n.t(S.setsec_sponsor_tap_qr), 11.5f, p.textTertiary, UiKit.SANS);
        hintTv.setGravity(Gravity.CENTER);
        hintTv.setPadding(0, dp(2), 0, 0);
        card.addView(hintTv, UiKit.lpWrap(this, 0, 0, 0, 0));

        card.setOnClickListener(v -> showEnlargedQr(label, drawableRes, directUrl));
        return card;
    }

    private void showEnlargedQr(String label, int drawableRes, String directUrl) {
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setGravity(Gravity.CENTER_HORIZONTAL);

        LinearLayout pad = new LinearLayout(this);
        pad.setGravity(Gravity.CENTER);
        pad.setBackground(UiKit.roundRect(this, Color.WHITE, 16f));
        pad.setPadding(dp(14), dp(14), dp(14), dp(14));
        ImageView iv = new ImageView(this);
        iv.setImageResource(drawableRes);
        iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
        int qrPx = dp(236);
        pad.addView(iv, new LinearLayout.LayoutParams(qrPx, qrPx));
        body.addView(pad, UiKit.lpWrap(this, 0, 4, 0, 0));

        TextView note = UiKit.text(this,
            directUrl != null ? I18n.t(S.setsec_sponsor_alipay_note) : I18n.t(S.setsec_sponsor_wechat_note),
            12.5f, p.textSecondary, UiKit.SANS);
        note.setGravity(Gravity.CENTER);
        note.setPadding(dp(4), dp(12), dp(4), 0);
        body.addView(note);

        UiKit.StyledDialog sd = UiKit.styledDialog(this, p, label, body);
        if (directUrl != null) {
            sd.addAction(I18n.t(S.setsec_sponsor_open_alipay), p.accentSoft, p.accentText, p.accentPressed, () -> {
                sd.dismiss();
                openExternalUrl(directUrl);
            });
        }
        sd.addAction(I18n.t(S.common_close), p.surfaceMuted, p.textSecondary, p.surfacePressed, sd::dismiss);
        sd.show();
    }

    private void openExternalUrl(String url) {
        try {
            Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
        } catch (Throwable e) {
            copyLink(I18n.t(S.setsec_link_label), url);
            Toast.makeText(this, I18n.t(S.setsec_link_no_app), Toast.LENGTH_LONG).show();
        }
    }

    private void copyLink(String label, String url) {
        ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText(label, url));
            Toast.makeText(this, I18n.t(S.setsec_link_copied, label), Toast.LENGTH_SHORT).show();
        }
    }

    private String appVersionName() {
        try {
            PackageManager pm = getPackageManager();
            PackageInfo pi = Build.VERSION.SDK_INT >= 33
                ? pm.getPackageInfo(getPackageName(), PackageManager.PackageInfoFlags.of(0))
                : getPackageInfoLegacy(pm);
            if (pi != null && pi.versionName != null && !pi.versionName.isEmpty()) return pi.versionName;
        } catch (Throwable ignored) {}
        return "0.4.2";
    }

    @SuppressWarnings("deprecation")
    private PackageInfo getPackageInfoLegacy(PackageManager pm) throws PackageManager.NameNotFoundException {
        return pm.getPackageInfo(getPackageName(), 0);
    }

    /* ======================== HELPERS ======================== */

    private LinearLayout valueChevron(String text) {
        LinearLayout trail = new LinearLayout(this);
        trail.setGravity(Gravity.CENTER_VERTICAL);
        TextView tv = UiKit.text(this, text, 14f, p.textSecondary, UiKit.SANS);
        UiKit.ellipsizeSingle(tv);
        tv.setMaxWidth(dp(150));
        trail.addView(tv);
        trail.addView(UiKit.chevron(this, p), UiKit.lpWrap(this, 4, 0, 0, 0));
        return trail;
    }

    private LinearLayout surfaceCard() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(UiKit.roundRect(this, p.surface, 20f));
        card.setPadding(dp(16), dp(16), dp(16), dp(16));
        return card;
    }

    private LinearLayout buttonRow() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        return row;
    }

    private TextView footerNote(String text) {
        TextView tv = UiKit.text(this, text, 12f, p.textTertiary, UiKit.SANS);
        tv.setLineSpacing(dp(2.5f), 1f);
        tv.setPadding(dp(4), dp(14), dp(4), dp(8));
        return tv;
    }

    private void watchDraft(UiKit.InputField field, java.util.function.Consumer<String> onText) {
        field.edit.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void afterTextChanged(Editable s) {
                onText.accept(s != null ? s.toString() : "");
            }
        });
    }

    private void syncAllAsync() {
        Context app = getApplicationContext();
        Thread t = new Thread(() -> Distro.syncAllInstalled(app), "SyncSettings");
        t.setDaemon(true);
        t.start();
    }

    private int dp(float v) { return UiKit.dp(this, v); }
}
