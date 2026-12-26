package today.honkai.oronix.ui;

import android.Manifest;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import today.honkai.oronix.I18n;
import today.honkai.oronix.S;
import today.honkai.oronix.core.PrefsStore;
import today.honkai.oronix.core.SystemSettingsIntents;
import today.honkai.oronix.distro.FlakeAssetSync;
import today.honkai.oronix.distro.InstanceStore;
import today.honkai.oronix.input.KeybindingLogic;
import today.honkai.oronix.usb.UsbBridgeClient;

/**
 * Thin router Activity for secondary settings screens.
 * Delegates section rendering, draft state, and live listeners to five cohesive
 * {@link SectionController} implementations.
 */
public final class SettingsSectionActivity extends OronixActivity {
    static final String EXTRA_SECTION = "section";
    static final String EXTRA_INSTANCE_ID = "instance_id";

    public static final String SECTION_APP_LANG = "app_lang";
    public static final String SECTION_STATUS_BAR = "status_bar";
    public static final String SECTION_CUTOUT = "cutout";
    public static final String SECTION_IME_MODE = "ime_mode";
    public static final String SECTION_BACK_MODE = "back_mode";
    public static final String SECTION_INPUT_CONTROLS = "input_controls";
    public static final String SECTION_KEYBINDINGS = "keybindings";
    public static final String SECTION_GAMEPAD = "gamepad";
    public static final String SECTION_USB = "usb";
    public static final String SECTION_FILE_DIALOG = "file_dialog";
    public static final String SECTION_EXT_DISPLAY = "ext_display";
    public static final String SECTION_AQUICAST = "aquicast";
    public static final String SECTION_NETWORK = "network";
    public static final String SECTION_LANG = "lang";
    public static final String SECTION_BINDS = "binds";
    public static final String SECTION_VK_ICD = "vk_icd";
    public static final String SECTION_HUD = "hud";
    public static final String SECTION_STORAGE = "storage";
    public static final String SECTION_AUDIO = "audio";
    public static final String SECTION_COMPAT = "compat";
    public static final String SECTION_PERMISSIONS = "permissions";
    public static final String SECTION_RELIABILITY = "reliability";
    public static final String SECTION_BACKUP = "backup";
    public static final String SECTION_UPDATES = "updates";
    public static final String SECTION_ABOUT = "about";
    static final String SECTION_SPONSOR = "sponsor";

    interface Host {
        SettingsSectionActivity activity();
        UiKit.Palette palette();
        UiKit.SubPage page();
        String instanceId();
        Handler uiHandler();
        boolean isAlive();
        void render();
        void syncI18n();
        void syncAllAsync();
        String versionName();
        int dpPx(float dp);
    }

    interface SectionController {
        default void onCreate(String section) {}
        void render(String section, FormBuilder form);
        default void onResume(String section) {}
        default void onPause(String section) {}
        default void onDestroy(String section) {}
        default void onConfigurationChanged(String section) {}
        default void onRequestPermissionsResult(String section, int req, String[] perms, int[] grants) {}
        default void onActivityResult(String section, int req, int res, Intent data) {}
    }

    public static Intent intent(Context ctx, String section) {
        Intent i = new Intent(ctx, SettingsSectionActivity.class);
        i.putExtra(EXTRA_SECTION, section);
        return i;
    }

    static Intent intentForInstance(Context ctx, String section, String instanceId) {
        Intent i = intent(ctx, section);
        if (instanceId != null && !instanceId.isEmpty()) i.putExtra(EXTRA_INSTANCE_ID, instanceId);
        return i;
    }

    public static String extResolutionShortLabel(String mode) {
        switch (PrefsStore.normalizeExtResolution(mode)) {
            case PrefsStore.EXT_RES_NATIVE_1X: return I18n.t(S.setsec_ext_res_native_1x_short);
            case PrefsStore.EXT_RES_NATIVE_2X: return I18n.t(S.setsec_ext_res_native_2x_short);
            case PrefsStore.EXT_RES_1080P_FIT: return I18n.t(S.setsec_ext_res_1080p_short);
            case PrefsStore.EXT_RES_720P_FIT:  return I18n.t(S.setsec_ext_res_720p_short);
            case PrefsStore.EXT_RES_AUTO:
            default:                       return I18n.t(S.setsec_ext_res_auto_short);
        }
    }

    public static String keybindingsSummary(Context ctx) {
        KeybindingLogic.Config cfg = PrefsStore.getKeybindings(ctx);
        if (cfg.isDefault()) return I18n.t(S.setsec_kbd_summary_default);
        return I18n.p(S.setsec_kbd_summary_custom_one, S.setsec_kbd_summary_custom_other, cfg.customCount());
    }

    public static String compatSummary(Context ctx) {
        return I18n.t(PrefsStore.isZinkEnabled(ctx)
            ? S.setsec_compat_summary_zink_on
            : S.setsec_compat_summary_zink_off);
    }

    /** Passive summary for the Global Settings USB row (zero Binder wake). */
    public static String usbBridgeSummary(Context ctx) {
        if (ctx == null || !PrefsStore.isUsbBridgeEnabled(ctx)) {
            return I18n.t(S.common_disabled);
        }
        UsbBridgeClient.StatusSnapshot snap = UsbBridgeClient.getInstance().getStatusSnapshot(ctx);
        switch (snap.state) {
            case NOT_INSTALLED:
                return I18n.t(S.setsec_usb_state_not_installed);
            case SIGNATURE_MISMATCH:
                return I18n.t(S.setsec_usb_state_mismatch);
            case COMPANION_POLICY_OFF:
                return I18n.t(S.setsec_usb_state_policy_off);
            case CONNECTED: {
                int count = snap.devices.size();
                if (count > 0) {
                    return I18n.p(S.setsec_usb_connected_one, S.setsec_usb_connected_other, count);
                }
                return I18n.t(S.common_enabled);
            }
            default:
                return I18n.t(S.common_enabled);
        }
    }

    public static int pendingPermissionsCount(Context ctx) {
        if (ctx == null) return 0;
        int cnt = 0;
        if (!SystemSettingsIntents.hasAllFilesAccess(ctx)
                && PrefsStore.usesExternalStorageBinds(ctx, null)) {
            cnt++;
        }
        if (Build.VERSION.SDK_INT >= 33
                && ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            cnt++;
        }
        if (!SystemSettingsIntents.isIgnoringBatteryOptimizations(ctx)) cnt++;
        return cnt;
    }

    public static String permissionsSummary(Context ctx) {
        int cnt = pendingPermissionsCount(ctx);
        return cnt == 0
            ? I18n.t(S.setsec_perm_summary_ready)
            : I18n.t(S.setsec_perm_summary_pending, cnt);
    }

    public static String updatePolicyShortLabel(Context ctx) {
        if (!PrefsStore.isAutoCheckUpdatesEnabled(ctx)) {
            return I18n.t(S.setsec_upd_policy_manual);
        }
        return I18n.t(PrefsStore.isUpdatesWifiOnly(ctx)
            ? S.setsec_upd_policy_auto_wifi
            : S.setsec_upd_policy_auto);
    }

    public static String formatShortTimestamp(long epochMs) {
        if (epochMs <= 0L) return "";
        return new SimpleDateFormat("MM-dd HH:mm", Locale.US).format(new Date(epochMs));
    }

    public static String updateSettingsSummary(Context ctx) {
        String policy = updatePolicyShortLabel(ctx);
        long lastMs = PrefsStore.getLastUpdateCheckMs(ctx);
        String timePart = lastMs > 0L
            ? I18n.t(S.setsec_upd_last_time, formatShortTimestamp(lastMs))
            : I18n.t(S.setsec_upd_last_never);
        return I18n.t(S.setsec_upd_summary, policy, timePart);
    }

    private final Handler uiHandler = new Handler(Looper.getMainLooper());
    private final Host host = new Host() {
        @Override public SettingsSectionActivity activity() { return SettingsSectionActivity.this; }
        @Override public UiKit.Palette palette() { return p; }
        @Override public UiKit.SubPage page() { return page; }
        @Override public String instanceId() { return instanceId; }
        @Override public Handler uiHandler() { return uiHandler; }
        @Override public boolean isAlive() { return SettingsSectionActivity.this.isAlive(); }
        @Override public void render() { SettingsSectionActivity.this.render(); }
        @Override public void syncI18n() { syncI18nVersion(); }
        @Override public void syncAllAsync() { SettingsSectionActivity.this.syncAllAsync(); }
        @Override public String versionName() { return appVersionName(); }
        @Override public int dpPx(float v) { return dp(v); }
    };

    private String section = SECTION_STATUS_BAR;
    private String instanceId;
    private SectionController controller;
    private int pendingScrollY = -1;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        Intent in = getIntent();
        String s = in != null ? in.getStringExtra(EXTRA_SECTION) : null;
        section = (s != null && !s.isEmpty()) ? s : SECTION_STATUS_BAR;
        instanceId = in != null ? in.getStringExtra(EXTRA_INSTANCE_ID) : null;
        if (instanceId != null && !instanceId.isEmpty() && InstanceStore.find(this, instanceId) == null) {
            Toast.makeText(this, I18n.t(S.common_instance_not_found), Toast.LENGTH_SHORT).show();
            finish();
            return;
        }

        initSubPage("", "", false);
        controller = createController(section);
        controller.onCreate(section);
        render();
    }

    private SectionController createController(String sec) {
        switch (sec) {
            case SECTION_STATUS_BAR:
            case SECTION_CUTOUT:
            case SECTION_FILE_DIALOG:
            case SECTION_EXT_DISPLAY:
            case SECTION_AQUICAST:
            case SECTION_HUD:
                return new SettingsDisplaySection(host);
            case SECTION_IME_MODE:
            case SECTION_BACK_MODE:
            case SECTION_INPUT_CONTROLS:
            case SECTION_KEYBINDINGS:
            case SECTION_GAMEPAD:
                return new SettingsInputSection(host);
            case SECTION_USB:
                return new SettingsUsbSection(host);
            case SECTION_NETWORK:
            case SECTION_LANG:
            case SECTION_VK_ICD:
                return new SettingsNetworkSection(host);
            case SECTION_BINDS:
            case SECTION_STORAGE:
            case SECTION_AUDIO:
            case SECTION_COMPAT:
            case SECTION_PERMISSIONS:
            case SECTION_RELIABILITY:
                return new SettingsSystemSection(host);
            case SECTION_APP_LANG:
            case SECTION_BACKUP:
            case SECTION_UPDATES:
            case SECTION_ABOUT:
            case SECTION_SPONSOR:
                return new SettingsAppSection(host);
            default:
                section = SECTION_STATUS_BAR;
                return new SettingsDisplaySection(host);
        }
    }

    @Override
    protected void onOronixResume() {
        if (controller != null) controller.onResume(section);
    }

    @Override
    protected void onOronixPause() {
        if (controller != null) controller.onPause(section);
    }

    @Override
    protected void onDestroy() {
        if (controller != null) controller.onDestroy(section);
        super.onDestroy();
    }

    @Override
    protected void onOronixConfigurationChanged(Configuration newConfig) {
        if (controller != null) controller.onConfigurationChanged(section);
    }

    @Override
    public void onRequestPermissionsResult(int req, String[] perms, int[] grants) {
        super.onRequestPermissionsResult(req, perms, grants);
        if (controller != null) controller.onRequestPermissionsResult(section, req, perms, grants);
    }

    @SuppressWarnings("deprecation")
    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (controller != null) controller.onActivityResult(section, req, res, data);
    }

    private void render() {
        if (page == null || controller == null) return;
        final int savedScrollY = pendingScrollY >= 0 ? pendingScrollY : page.scroll.getScrollY();
        pendingScrollY = savedScrollY;
        page.col.removeAllViews();
        controller.render(section, FormBuilder.into(this, p, page.col));
        if (savedScrollY > 0) {
            page.scroll.post(() -> {
                int targetY = pendingScrollY;
                pendingScrollY = -1;
                if (targetY > 0 && isAlive() && page != null) {
                    page.scroll.scrollTo(0, targetY);
                }
            });
        } else {
            pendingScrollY = -1;
        }
    }

    private void syncAllAsync() {
        FlakeAssetSync.syncAllInstalledAsync(this);
    }
}
