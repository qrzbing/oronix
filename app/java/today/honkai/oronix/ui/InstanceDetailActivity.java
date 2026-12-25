package today.honkai.oronix.ui;

import android.content.Context;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Bundle;
import android.provider.DocumentsContract;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.TextView;
import android.widget.Toast;
import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import today.honkai.oronix.I18n;
import today.honkai.oronix.LinuxService;
import today.honkai.oronix.OronixDocumentsProvider;
import today.honkai.oronix.R;
import today.honkai.oronix.S;
import today.honkai.oronix.ShortcutLaunchActivity;
import today.honkai.oronix.WaylandServer;
import today.honkai.oronix.core.GuestConfigLogic;
import today.honkai.oronix.core.PosixFs;
import today.honkai.oronix.core.SystemSettingsIntents;
import today.honkai.oronix.desktop.DesktopHostActivity;
import today.honkai.oronix.desktop.DesktopWmLogic;
import today.honkai.oronix.display.ViewportLayoutLogic;
import today.honkai.oronix.display.WindowTaskMatcher;
import today.honkai.oronix.distro.AppCatalog;
import today.honkai.oronix.distro.FlakeAssetSync;
import today.honkai.oronix.distro.Instance;
import today.honkai.oronix.distro.InstanceProvisioner;
import today.honkai.oronix.distro.InstanceStore;
import today.honkai.oronix.distro.SharedNixStore;
import today.honkai.oronix.gpu.GpuDeviceProbe;
import today.honkai.oronix.gpu.TurnipActivity;
import today.honkai.oronix.gpu.TurnipLogic;
import today.honkai.oronix.gpu.TurnipStore;
import today.honkai.oronix.platform.ReliabilityMonitor;
import today.honkai.oronix.platform.TerminalActivity;
import today.honkai.oronix.store.StoreActivity;
import today.honkai.oronix.template.ConfigBundleLogic;
import today.honkai.oronix.template.ConfigTransferHelper;
import today.honkai.oronix.template.TemplateApplyHelper;
import today.honkai.oronix.template.TemplateLogic;
import today.honkai.oronix.template.TemplateStore;
import today.honkai.oronix.template.TemplatesActivity;

public final class InstanceDetailActivity extends OronixActivity {
    public static final String EXTRA_INSTANCE_ID = "instance_id";

    private static final int FILTER_ALL = 0;
    private static final int FILTER_GUI = 1;
    private static final int FILTER_TERM = 2;
    private static final int REQ_IMPORT_TURNIP = 304;
    private static final int REQ_STORAGE = 305;
    private static final int REQ_EXPORT_INSTANCE = 320;
    private static final int REQ_IMPORT_CONFIG = 321;

    private String instanceId;
    private int lastCols = 1;
    private boolean pendingStorageCheck;
    private int filterMode = FILTER_ALL;
    private boolean showHidden = false;
    private String searchQuery = "";

    private LinearLayout heroHost;
    private TextView appsHeader;
    private LinearLayout appsContainer;
    private ImageView clearSearchBtn;

    private List<AppCatalog.LinuxApp> allApps = new ArrayList<>();
    private final Map<String, Bitmap> iconMap = new HashMap<>();
    private TurnipLogic.VariantMismatch gpuVariantMismatch = TurnipLogic.VariantMismatch.NONE;
    private int gpuMismatchGen;
    private final Runnable stateListener = this::refreshHero;
    private final WaylandServer.WindowListener winListener = new WaylandServer.WindowListener() {
        @Override public void onWindowOpened(int winId, String title, String appId, String instanceId) {}
        @Override public void onWindowClosed(int winId) {}
        @Override public void onWindowChanged(int winId) {
            if (isAlive()) refreshHero();
        }
    };

    @Override
    protected boolean canAutoRecreate() {
        return !hasActiveProgress();
    }

    @Override
    protected boolean needsRecreateOnConfigChange(Configuration newConfig) {
        return UiKit.gridColumns(this) != lastCols;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        lastCols = UiKit.gridColumns(this);
        instanceId = getIntent() != null ? getIntent().getStringExtra(EXTRA_INSTANCE_ID) : null;
        Instance inst = InstanceStore.find(this, instanceId);
        if (inst == null) {
            Toast.makeText(this, I18n.t(S.common_instance_not_found), Toast.LENGTH_SHORT).show();
            finish();
            return;
        }

        initSubPage(inst.name, formatSubtitle(inst), true);
        if (page.collapsedTitle.getLayoutParams() instanceof FrameLayout.LayoutParams) {
            ((FrameLayout.LayoutParams) page.collapsedTitle.getLayoutParams()).setMarginEnd(dp(100));
        }

        ImageView gear = UiKit.iconButton(this, p, R.drawable.ic_settings, p.textPrimary, I18n.t(S.inst_cd_settings));
        gear.setOnClickListener(v -> showInstanceSettings());
        ImageView more = UiKit.iconButton(this, p, R.drawable.ic_more, p.textPrimary, I18n.t(S.inst_cd_more));
        more.setOnClickListener(this::showOverflowMenu);
        page.rightActions.addView(gear);
        page.rightActions.addView(more, UiKit.lpWrap(this, 2, 0, 0, 0));

        heroHost = new LinearLayout(this);
        heroHost.setOrientation(LinearLayout.VERTICAL);
        page.col.addView(heroHost, UiKit.lpMatchWrap(this, 4, 0));

        /* Apps Section Header */
        LinearLayout appHdr = new LinearLayout(this);
        appHdr.setOrientation(LinearLayout.HORIZONTAL);
        appHdr.setGravity(Gravity.CENTER_VERTICAL);

        appsHeader = UiKit.text(this, I18n.t(S.inst_apps_header), 13.5f, p.textSecondary, UiKit.SANS_MED);
        appsHeader.setPadding(dp(4), 0, 0, 0);
        appHdr.addView(appsHeader, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        ImageView storeBtn = UiKit.iconButton(this, p, R.drawable.ic_box, p.textPrimary, I18n.t(S.inst_cd_store));
        storeBtn.setOnClickListener(v -> StoreActivity.open(this, inst.id));
        if (!new File(inst.rootfsDir(), "usr/bin/nix").exists()) storeBtn.setVisibility(View.GONE);
        ImageView tuneBtn = UiKit.iconButton(this, p, R.drawable.ic_tune, p.textPrimary, I18n.t(S.inst_cd_filter));
        tuneBtn.setOnClickListener(this::showFilterMenu);
        ImageView refBtn = UiKit.iconButton(this, p, R.drawable.ic_refresh, p.textPrimary, I18n.t(S.inst_cd_refresh_apps));
        refBtn.setOnClickListener(v -> scanApps(true));
        ImageView addAppBtn = UiKit.iconButton(this, p, R.drawable.ic_add, p.textPrimary, I18n.t(S.inst_cd_add_app));
        addAppBtn.setOnClickListener(v -> {
            Instance cur = InstanceStore.find(this, instanceId);
            if (cur != null) {
                InstanceAppDialogs.showAddCustomAppDialog(this, p, cur, null, () -> scanApps(true));
            }
        });
        appHdr.addView(storeBtn);
        appHdr.addView(tuneBtn, UiKit.lpWrap(this, 2, 0, 0, 0));
        appHdr.addView(refBtn, UiKit.lpWrap(this, 2, 0, 0, 0));
        appHdr.addView(addAppBtn, UiKit.lpWrap(this, 2, 0, 0, 0));
        page.col.addView(appHdr, UiKit.lpMatchWrap(this, 20, 10));

        /* Search Pill */
        LinearLayout searchBar = new LinearLayout(this);
        searchBar.setOrientation(LinearLayout.HORIZONTAL);
        searchBar.setGravity(Gravity.CENTER_VERTICAL);
        searchBar.setBackground(UiKit.roundRect(this, p.surfaceMuted, 16f));
        searchBar.setMinimumHeight(dp(46));
        searchBar.setPadding(dp(14), dp(4), dp(8), dp(4));

        ImageView sIcon = new ImageView(this);
        sIcon.setImageResource(R.drawable.ic_search);
        sIcon.setImageTintList(ColorStateList.valueOf(p.textTertiary));
        searchBar.addView(sIcon, new LinearLayout.LayoutParams(dp(18), dp(18)));

        EditText searchEt = new EditText(this);
        searchEt.setBackground(null);
        searchEt.setSingleLine(true);
        searchEt.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH);
        searchEt.setHint(I18n.t(S.inst_search_hint));
        searchEt.setHintTextColor(p.textTertiary);
        searchEt.setTextColor(p.textPrimary);
        searchEt.setTextSize(14.5f);
        searchEt.setTypeface(UiKit.SANS);
        searchEt.setPadding(dp(10), dp(6), dp(6), dp(6));
        UiKit.watchText(searchEt, s -> {
            searchQuery = s.trim().toLowerCase(I18n.currentLocale());
            clearSearchBtn.setVisibility(searchQuery.isEmpty() ? View.GONE : View.VISIBLE);
            renderApps();
        });
        searchBar.addView(searchEt, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        clearSearchBtn = UiKit.iconButton(this, p, R.drawable.ic_close, p.textTertiary, I18n.t(S.inst_cd_clear_search));
        clearSearchBtn.setLayoutParams(new LinearLayout.LayoutParams(dp(34), dp(34)));
        clearSearchBtn.setPadding(dp(8), dp(8), dp(8), dp(8));
        clearSearchBtn.setVisibility(View.GONE);
        clearSearchBtn.setOnClickListener(v -> searchEt.setText(""));
        searchBar.addView(clearSearchBtn);
        page.col.addView(searchBar, UiKit.lpMatchWrap(this, 0, 12));

        appsContainer = new LinearLayout(this);
        appsContainer.setOrientation(LinearLayout.VERTICAL);
        page.col.addView(appsContainer, UiKit.lpMatchWrap(this, 0, 0));

        refreshHero();
        scanApps(false);
    }

    @Override
    protected void onOronixResume() {
        LinuxService.addStateListener(stateListener);
        WaylandServer.addWindowListener(winListener);
        if (pendingStorageCheck) {
            pendingStorageCheck = false;
            if (SystemSettingsIntents.hasAllFilesAccess(this)) {
                String msg = LinuxService.runningCount() > 0
                    ? I18n.t(S.main_storage_granted_restart)
                    : I18n.t(S.main_storage_granted);
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
            }
        }
        refreshHero();
        refreshGpuMismatchAsync();
        if (!AppCatalog.isCached(instanceId)) scanApps(false);
    }

    @Override
    protected void onOronixPause() {
        LinuxService.removeStateListener(stateListener);
        WaylandServer.removeWindowListener(winListener);
    }

    @Override
    protected void onDestroy() {
        LinuxService.removeStateListener(stateListener);
        WaylandServer.removeWindowListener(winListener);
        super.onDestroy();
    }

    private static String formatSubtitle(Instance inst) {
        StringBuilder sb = new StringBuilder();
        sb.append(inst.distroLabel()).append("  ·  ").append(inst.id);
        if (inst.cachedSizeBytes > 0) {
            sb.append("  ·  ").append(InstanceStore.formatBytes(inst.cachedSizeBytes));
        }
        if (inst.scale120 > 0) {
            sb.append("  ·  ").append(ViewportLayoutLogic.formatScale(inst.scale120));
        }
        return sb.toString();
    }

    private void refreshHero() {
        Instance inst = InstanceStore.find(this, instanceId);
        if (inst == null) { finish(); return; }
        page.setTitle(inst.name);
        page.setSubtitle(formatSubtitle(inst));

        boolean running = LinuxService.isRunning(inst.id);
        heroHost.removeAllViews();

        FrameLayout card = running
            ? UiKit.watermarkCard(this, p.greenBgStart, p.greenBgEnd, 22f, R.drawable.ic_check_badge, 0, 128, 18, 28)
            : UiKit.watermarkCard(this, p.surface, p.surface, 22f, R.drawable.ic_power, p.watermarkMuted, 132, 20, 32);

        LinearLayout inner = new LinearLayout(this);
        inner.setOrientation(LinearLayout.VERTICAL);
        inner.setPadding(dp(20), dp(18), dp(20), dp(18));

        TextView st = UiKit.text(this, running ? I18n.t(S.common_running) : I18n.t(S.common_stopped), 20f,
            running ? p.greenBtnText : p.textPrimary, UiKit.SANS_BOLD);
        inner.addView(st);

        LinearLayout chips = UiKit.buttonRow(this);
        TurnipLogic.GpuState gpuState = TurnipStore.classifyInstanceGpu(this, inst);
        String instFam = TurnipStore.detectInstanceDriverFamily(this, inst);
        chips.addView(UiKit.metaChip(this, p, TurnipLogic.gpuBadgeLabel(gpuState, instFam), R.drawable.ic_gpu, running));
        String effUser = inst.effectiveUsername();
        chips.addView(UiKit.metaChip(this, p,
            inst.fakeRoot ? "fake-root" : (effUser.isEmpty() ? I18n.t(S.inst_user_normal_chip) : effUser), R.drawable.ic_shield, running),
            UiKit.lpWrap(this, 6, 0, 0, 0));
        if (running) {
            int ac = RunningTasksDialog.activeItemCount(inst.id);
            chips.addView(UiKit.clickableMetaChip(this, p,
                WindowTaskMatcher.formatInstanceChipLabel(ac, true), R.drawable.ic_apps, true,
                v -> RunningTasksDialog.show(this, inst.id)),
                UiKit.lpWrap(this, 6, 0, 0, 0));
        }
        inner.addView(chips, UiKit.lpWrap(this, 0, 10, 0, 0));

        LinearLayout btns = UiKit.buttonRow(this);
        if (running) {
            LinearLayout stopBtn = UiKit.tonalButton(this, I18n.t(S.inst_btn_shutdown), R.drawable.ic_power, p.greenBtnBg, p.greenBtnText, p.greenPill);
            stopBtn.setOnClickListener(v -> LinuxService.stopInstance(this, inst.id));
            LinearLayout restartBtn = UiKit.tonalButton(this, I18n.t(S.main_restart_btn), R.drawable.ic_refresh, p.greenBtnBg, p.greenBtnText, p.greenPill);
            restartBtn.setOnClickListener(v -> LinuxService.restartInstance(this, inst.id));
            LinearLayout termBtn = UiKit.tonalButton(this, I18n.t(S.tasks_term_title), R.drawable.ic_terminal, p.greenBtnBg, p.greenBtnText, p.greenPill);
            termBtn.setOnClickListener(v -> openTerminal(inst.id));
            btns.addView(stopBtn);
            btns.addView(restartBtn, UiKit.lpWrap(this, 8, 0, 0, 0));
            btns.addView(termBtn, UiKit.lpWrap(this, 8, 0, 0, 0));
        } else {
            LinearLayout startBtn = UiKit.tonalButton(this, I18n.t(S.common_start), R.drawable.ic_play, p.accentSoft, p.accentText, p.accentPressed);
            startBtn.setOnClickListener(v -> LinuxService.startInstance(this, inst.id));
            LinearLayout termBtn = UiKit.tonalButton(this, I18n.t(S.tasks_term_title), R.drawable.ic_terminal, p.surfaceMuted, p.textPrimary, p.surfacePressed);
            termBtn.setOnClickListener(v -> openTerminal(inst.id));
            btns.addView(startBtn);
            btns.addView(termBtn, UiKit.lpWrap(this, 8, 0, 0, 0));
        }
        inner.addView(btns, UiKit.lpWrap(this, 0, 16, 0, 0));
        if (running && DesktopWmLogic.isEnabled(inst.desktopWm)) {
            LinearLayout desktopRow = UiKit.buttonRow(this);
            LinearLayout openDesktopBtn = UiKit.tonalButton(this, I18n.t(S.inst_btn_open_desktop),
                R.drawable.ic_display, p.greenBtnBg, p.greenBtnText, p.greenPill);
            openDesktopBtn.setOnClickListener(v ->
                startActivity(DesktopHostActivity.buildIntent(this, inst.id)));
            desktopRow.addView(openDesktopBtn);
            inner.addView(desktopRow, UiKit.lpWrap(this, 0, 8, 0, 0));
        }

        card.addView(inner, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        heroHost.addView(card, UiKit.lpMatchWrap(this, 0, 0));

        GuideBanners.maybeAddStorageGuide(this, p, heroHost, inst, this::openStoragePermissionSettings, this::refreshHero);

        if (FlakeAssetSync.isRuntimeBaseMissing(this, inst)) {
            LinearLayout banner = new LinearLayout(this);
            banner.setOrientation(LinearLayout.VERTICAL);
            banner.setBackground(UiKit.rippleRound(this, p.dangerSoft, p.surfacePressed, 16f));
            banner.setPadding(dp(16), dp(12), dp(16), dp(12));
            banner.setClickable(true);
            banner.setFocusable(true);
            banner.addView(UiKit.text(this, I18n.t(S.inst_runtime_missing_title),
                14f, p.danger, UiKit.SANS_BOLD));
            TextView sub = UiKit.text(this, I18n.t(S.inst_runtime_missing_sub),
                12.5f, p.textSecondary, UiKit.SANS);
            sub.setPadding(0, dp(2), 0, 0);
            banner.addView(sub);
            banner.setOnClickListener(v -> installRuntimeBase(inst));
            heroHost.addView(banner, UiKit.lpMatchWrap(this, 10, 0));
            return;
        }

        if (gpuVariantMismatch != null && gpuVariantMismatch.hasMismatch()) {
            LinearLayout banner = new LinearLayout(this);
            banner.setOrientation(LinearLayout.VERTICAL);
            banner.setBackground(UiKit.rippleRound(this, p.dangerSoft, p.surfacePressed, 16f));
            banner.setPadding(dp(16), dp(12), dp(16), dp(12));
            banner.setClickable(true);
            banner.setFocusable(true);
            banner.addView(UiKit.text(this, I18n.t(S.turnip_variant_mismatch_title),
                14f, p.danger, UiKit.SANS_BOLD));
            TextView sub = UiKit.text(this, TurnipLogic.formatMismatchSummary(gpuVariantMismatch),
                12.5f, p.textSecondary, UiKit.SANS);
            sub.setPadding(0, dp(2), 0, 0);
            banner.addView(sub);
            boolean openHost = gpuVariantMismatch.kind == TurnipLogic.VariantMismatchKind.HOST_NOT_RECOMMENDED
                || (gpuVariantMismatch.hostNotRecommended && !gpuVariantMismatch.guestNotRecommended);
            banner.setOnClickListener(v -> {
                if (openHost) startActivity(TurnipActivity.intent(this, true, null));
                else openInstanceTurnip(inst);
            });
            heroHost.addView(banner, UiKit.lpMatchWrap(this, 10, 0));
        }
    }

    private void refreshGpuMismatchAsync() {
        Instance inst = InstanceStore.find(this, instanceId);
        if (inst == null || !"arm64-v8a".equals(InstanceProvisioner.deviceAbi())) {
            if (gpuVariantMismatch != null && gpuVariantMismatch.hasMismatch()) {
                gpuVariantMismatch = TurnipLogic.VariantMismatch.NONE;
                refreshHero();
            }
            return;
        }
        final int gen = ++gpuMismatchGen;
        final Context app = getApplicationContext();
        AsyncActionRunner.runAsync(this, () -> {
            String gpu = GpuDeviceProbe.probeGpuRenderer();
            TurnipLogic.DeviceRecommendation rec = GpuDeviceProbe.probeRecommendation(app, gpu);
            TurnipLogic.DriverCatalog cat = TurnipStore.readCachedCatalog(app);
            return TurnipStore.evaluateInstanceVariantMismatch(app, inst, rec, cat);
        }, mismatch -> {
            if (gen != gpuMismatchGen || !isAlive()) return;
            TurnipLogic.VariantMismatch next = mismatch != null ? mismatch : TurnipLogic.VariantMismatch.NONE;
            if (!next.sameAs(gpuVariantMismatch)) {
                gpuVariantMismatch = next;
                refreshHero();
            }
        }, null);
    }

    private void scanApps(boolean force) {
        Instance inst = InstanceStore.find(this, instanceId);
        if (inst == null) return;
        Context appCtx = getApplicationContext();
        AsyncActionRunner.runAsync(this, () -> {
            List<AppCatalog.LinuxApp> list = AppCatalog.scan(inst, force);
            int visCount = 0;
            for (AppCatalog.LinuxApp a : list) {
                if (AppCatalog.isVisible(inst, a)) visCount++;
            }
            if (inst.cachedAppCount != visCount) {
                inst.cachedAppCount = visCount;
                InstanceStore.save(appCtx);
            }
            return list;
        }, list -> {
            allApps = list;
            renderApps();
            if (force) Toast.makeText(this,
                I18n.p(S.inst_scanned_apps_one, S.inst_scanned_apps_other, list.size()), Toast.LENGTH_SHORT).show();
        }, null);
    }

    private void renderApps() {
        Instance inst = InstanceStore.find(this, instanceId);
        if (inst == null) return;
        List<AppCatalog.LinuxApp> filtered = new ArrayList<>();
        for (AppCatalog.LinuxApp a : allApps) {
            boolean visible = AppCatalog.isVisible(inst, a);
            if (!showHidden && !visible) continue;
            if (filterMode == FILTER_GUI && a.terminal) continue;
            if (filterMode == FILTER_TERM && !a.terminal) continue;
            if (!searchQuery.isEmpty()) {
                String hay = (a.name + " " + a.execBase + " " + a.key + " " + a.execClean).toLowerCase(I18n.currentLocale());
                if (!hay.contains(searchQuery)) continue;
            }
            filtered.add(a);
        }
        appsHeader.setText(filtered.isEmpty()
            ? I18n.t(S.inst_apps_header) : I18n.t(S.inst_apps_header_count, filtered.size()));
        appsContainer.removeAllViews();

        if (filtered.isEmpty()) {
            appsContainer.addView(UiKit.emptyStateCard(this, p, R.drawable.ic_apps,
                searchQuery.isEmpty() ? I18n.t(S.inst_empty_apps_title) : I18n.t(S.inst_empty_search_title),
                searchQuery.isEmpty() ? I18n.t(S.inst_empty_apps_sub) : I18n.t(S.inst_empty_search_sub),
                null, 0, null), UiKit.lpMatchWrap(this, 0, 0));
            return;
        }

        List<View> cards = new ArrayList<>(filtered.size());
        for (AppCatalog.LinuxApp app : filtered) cards.add(buildAppCard(inst, app));
        UiKit.addToGrid(this, appsContainer, cards, UiKit.gridColumns(this), 10);
    }

    private View buildAppCard(Instance inst, AppCatalog.LinuxApp app) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.HORIZONTAL);
        card.setGravity(Gravity.CENTER_VERTICAL);
        card.setBackground(UiKit.rippleRound(this, p.surface, p.surfacePressed, 18f));
        card.setClickable(true);
        card.setFocusable(true);
        card.setPadding(dp(14), dp(12), dp(8), dp(12));
        card.setOnClickListener(v -> launchApp(inst, app));
        card.setOnLongClickListener(v -> { showAppMenu(v, inst, app); return true; });

        ImageView icon = new ImageView(this);
        icon.setScaleType(ImageView.ScaleType.FIT_CENTER);
        UiKit.clipRounded(icon, dp(10));
        Bitmap existing = iconMap.get(app.key);
        if (existing != null) {
            icon.setImageBitmap(existing);
        } else {
            icon.setImageBitmap(AppCatalog.makeMonogram(app.name, 96));
            icon.setTag(app.key);
            AppCatalog.loadIconAsync(this, inst, app, bmp -> {
                if (bmp != null) {
                    iconMap.put(app.key, bmp);
                    if (app.key.equals(icon.getTag())) icon.setImageBitmap(bmp);
                }
            });
        }
        card.addView(icon, new LinearLayout.LayoutParams(dp(42), dp(42)));

        LinearLayout info = new LinearLayout(this);
        info.setOrientation(LinearLayout.VERTICAL);
        TextView name = UiKit.text(this, app.name, 15.5f, p.textPrimary, UiKit.SANS_MED);
        UiKit.ellipsizeSingle(name);
        info.addView(name);

        String subTxt = !app.execBase.isEmpty() ? app.execBase : app.key;
        if (app.key.endsWith(".desktop") && !app.key.equalsIgnoreCase(app.execBase + ".desktop")) {
            subTxt = app.key.substring(0, app.key.length() - 8);
        }
        TextView sub = UiKit.text(this, subTxt, 12f, p.textSecondary, UiKit.SANS);
        UiKit.ellipsizeSingle(sub);
        sub.setPadding(0, dp(2), 0, 0);
        info.addView(sub);

        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        ilp.setMarginStart(dp(12));
        ilp.setMarginEnd(dp(8));
        card.addView(info, ilp);

        Instance.AppOverride ov = inst.appOverrides.get(app.key);
        boolean hasOv = ov != null && !ov.isEmpty();
        String tag;
        int tagBg = p.surfaceMuted, tagFg = p.textSecondary;
        if (!AppCatalog.isVisible(inst, app)) {
            tag = I18n.t(S.inst_tag_hidden);
        } else if (hasOv) {
            boolean hasSc = ov.scale120 > 0;
            String wsShort = ViewportLayoutLogic.formatWindowSizeShort(ov.windowSize);
            String oLbl = ViewportLayoutLogic.ORIENT_LANDSCAPE.equals(ov.orientation) ? I18n.t(S.inst_orient_landscape)
                : (ViewportLayoutLogic.ORIENT_PORTRAIT.equals(ov.orientation) ? I18n.t(S.inst_orient_portrait) : "");
            String oShort = ViewportLayoutLogic.ORIENT_LANDSCAPE.equals(ov.orientation) ? I18n.t(S.inst_orient_landscape_short)
                : (ViewportLayoutLogic.ORIENT_PORTRAIT.equals(ov.orientation) ? I18n.t(S.inst_orient_portrait_short) : "");
            List<String> tagParts = new ArrayList<>(3);
            if (!wsShort.isEmpty()) tagParts.add(wsShort);
            if (hasSc) tagParts.add(ViewportLayoutLogic.formatScale(ov.scale120));
            if (!oShort.isEmpty()) tagParts.add(tagParts.isEmpty() ? oLbl : oShort);
            tag = !tagParts.isEmpty() ? String.join(" ", tagParts) : I18n.t(S.inst_tag_customized);
            tagBg = p.accentSoft; tagFg = p.accentText;
        } else if (app.custom) {
            tag = I18n.t(S.common_custom);
        } else if (app.terminal) {
            tag = I18n.t(S.tasks_term_title);
        } else {
            tag = "GUI";
        }
        card.addView(UiKit.pill(this, tag, tagBg, tagFg, 0, 24, 11f, 999f));

        ImageView dots = UiKit.iconButton(this, p, R.drawable.ic_dots, p.textTertiary, I18n.t(S.inst_cd_actions));
        dots.setLayoutParams(new LinearLayout.LayoutParams(dp(34), dp(34)));
        dots.setPadding(dp(7), dp(7), dp(7), dp(7));
        dots.setOnClickListener(v -> showAppMenu(v, inst, app));
        card.addView(dots, UiKit.lpWrap(this, 2, 0, 0, 0));
        return card;
    }

    private void launchApp(Instance inst, AppCatalog.LinuxApp app) {
        Intent i = new Intent(this, ShortcutLaunchActivity.class);
        i.setAction(ShortcutLaunchActivity.ACTION_LAUNCH);
        i.putExtra(ShortcutLaunchActivity.EXTRA_INSTANCE_ID, inst.id);
        i.putExtra(ShortcutLaunchActivity.EXTRA_APP_KEY, app.key);
        startActivity(i);
    }

    private void openTerminal(String instId) {
        Intent i = new Intent(this, TerminalActivity.class);
        i.putExtra(TerminalActivity.EXTRA_INSTANCE_ID, instId);
        startActivity(i);
    }

    /* ======================== MENUS & DIALOGS ======================== */

    private void openInstanceFiles(Instance inst) {
        Uri rootUri = DocumentsContract.buildRootUri(OronixDocumentsProvider.AUTHORITY, inst.id);
        try {
            Intent view = new Intent(Intent.ACTION_VIEW);
            view.setDataAndType(rootUri, DocumentsContract.Root.MIME_TYPE_ITEM);
            startActivity(view);
            return;
        } catch (Throwable ignored) {}
        try {
            Intent browse = new Intent("android.provider.action.BROWSE");
            browse.setDataAndType(rootUri, DocumentsContract.Root.MIME_TYPE_ITEM);
            startActivity(browse);
            return;
        } catch (Throwable ignored) {}
        Toast.makeText(this, I18n.t(S.inst_err_open_files), Toast.LENGTH_SHORT).show();
    }

    private void showOverflowMenu(View anchor) {
        Instance inst = InstanceStore.find(this, instanceId);
        if (inst == null) return;
        PopupMenu pm = new PopupMenu(this, anchor);
        pm.getMenu().add(0, 1, 0, I18n.t(S.tasks_open_terminal));
        pm.getMenu().add(0, 13, 1, I18n.t(S.inst_menu_open_files));
        if (new File(inst.rootfsDir(), "usr/bin/nix").exists()) {
            pm.getMenu().add(0, 6, 2, I18n.t(S.inst_cd_store));
            pm.getMenu().add(0, 10, 3, I18n.t(S.inst_menu_apply_tpl));
        }
        pm.getMenu().add(0, 9, 5, I18n.t(S.inst_menu_update_runtime));
        if (new File(inst.rootfsDir(), "usr/bin/nix").exists()) {
            pm.getMenu().add(0, 14, 6, I18n.t(S.inst_menu_update_managed_base));
        }
        pm.getMenu().add(0, 8, 7, I18n.t(S.inst_menu_edit_config));
        pm.getMenu().add(0, 15, 8, I18n.t(S.setsec_backup_inst_export_menu));
        pm.getMenu().add(0, 16, 9, I18n.t(S.setsec_backup_inst_import_menu));
        pm.getMenu().add(0, 2, 10, I18n.t(S.tasks_menu_logs));
        pm.getMenu().add(0, 3, 11, I18n.t(S.inst_menu_shortcut_perm));
        pm.getMenu().add(0, 4, 12, I18n.t(S.inst_menu_reset));
        pm.getMenu().add(0, 5, 13, I18n.t(S.inst_menu_delete));
        pm.setOnMenuItemClickListener(item -> {
            int id = item.getItemId();
            if (id == 1) openTerminal(inst.id);
            else if (id == 13) openInstanceFiles(inst);
            else if (id == 6) StoreActivity.open(this, inst.id);
            else if (id == 10) showApplyTemplateDialog(inst);
            else if (id == 9) installRuntimeBase(inst);
            else if (id == 14) updateManagedBase(inst);
            else if (id == 8) ConfigEditorActivity.open(this, inst.id, null);
            else if (id == 15) startExportInstanceConfig(inst);
            else if (id == 16) showImportConfigDialog(inst);
            else if (id == 2) {
                Intent i = new Intent(this, LogActivity.class);
                i.putExtra(LogActivity.EXTRA_INSTANCE_ID, inst.id);
                startActivity(i);
            } else if (id == 3) openAppDetailsSettings();
            else if (id == 4) confirmReset(inst);
            else if (id == 5) confirmDelete(inst);
            return true;
        });
        pm.show();
    }

    private void showFilterMenu(View anchor) {
        PopupMenu pm = new PopupMenu(this, anchor);
        pm.getMenu().add(0, 1, 0, (filterMode == FILTER_ALL ? "✓ " : "") + I18n.t(S.inst_filter_all));
        pm.getMenu().add(0, 2, 1, (filterMode == FILTER_GUI ? "✓ " : "") + I18n.t(S.inst_filter_gui));
        pm.getMenu().add(0, 3, 2, (filterMode == FILTER_TERM ? "✓ " : "") + I18n.t(S.inst_filter_term));
        pm.getMenu().add(0, 4, 3, (showHidden ? "✓ " : "") + I18n.t(S.inst_filter_show_hidden));
        pm.setOnMenuItemClickListener(item -> {
            int id = item.getItemId();
            if (id == 1) filterMode = FILTER_ALL;
            else if (id == 2) filterMode = FILTER_GUI;
            else if (id == 3) filterMode = FILTER_TERM;
            else if (id == 4) showHidden = !showHidden;
            renderApps();
            return true;
        });
        pm.show();
    }

    private void showAppMenu(View anchor, Instance inst, AppCatalog.LinuxApp app) {
        PopupMenu pm = new PopupMenu(this, anchor);
        pm.getMenu().add(0, 1, 0, I18n.t(S.common_start));
        pm.getMenu().add(0, 2, 1, I18n.t(S.inst_app_menu_pin));
        pm.getMenu().add(0, 3, 2, I18n.t(S.inst_app_menu_edit));
        boolean hidden = !AppCatalog.isVisible(inst, app);
        if (!app.hiddenByDefault) pm.getMenu().add(0, 4, 3, hidden ? I18n.t(S.inst_app_menu_unhide) : I18n.t(S.inst_app_menu_hide));
        if (app.custom) pm.getMenu().add(0, 5, 4, I18n.t(S.inst_app_menu_del_custom));
        pm.setOnMenuItemClickListener(item -> {
            int id = item.getItemId();
            if (id == 1) {
                launchApp(inst, app);
            } else if (id == 2) {
                Bitmap bmp = iconMap.get(app.key);
                if (bmp == null) bmp = AppCatalog.getCachedIcon(this, inst, app);
                if (!AppCatalog.pinShortcut(this, inst, app, bmp)) {
                    UiKit.styledConfirmDialog(this, p, I18n.t(S.inst_pin_failed_title),
                        I18n.t(S.inst_pin_failed_msg), I18n.t(S.inst_pin_go_settings),
                        false, this::openAppDetailsSettings);
                }
            } else if (id == 3) {
                InstanceAppDialogs.showEditAppDialog(this, p, inst, app, this::renderApps);
            } else if (id == 4) {
                Instance.AppOverride ov = inst.appOverrides.computeIfAbsent(app.key, k -> new Instance.AppOverride());
                ov.hidden = !ov.hidden;
                if (ov.isEmpty()) inst.appOverrides.remove(app.key);
                InstanceStore.save(this);
                renderApps();
            } else if (id == 5) {
                inst.customApps.removeIf(c -> c.key.equals(app.key));
                inst.appOverrides.remove(app.key);
                InstanceStore.save(this);
                AppCatalog.invalidate(inst.id);
                scanApps(true);
            }
            return true;
        });
        pm.show();
    }

    private void showInstanceSettings() {
        Instance inst = InstanceStore.find(this, instanceId);
        if (inst == null) return;
        InstanceSettingsDialog.show(this, p, inst, new InstanceSettingsDialog.Callbacks() {
            @Override public void openInstanceTurnip(Instance i) { InstanceDetailActivity.this.openInstanceTurnip(i); }
            @Override public void showApplyTemplateDialog(Instance i) { InstanceDetailActivity.this.showApplyTemplateDialog(i); }
            @Override public void openStoragePermissionSettings() { InstanceDetailActivity.this.openStoragePermissionSettings(); }
            @Override public void onSaved(boolean userChanged, boolean baseProfileChanged) {
                if (userChanged) scanApps(true);
                refreshHero();
                refreshGpuMismatchAsync();
                if (baseProfileChanged && isAlive()) {
                    Instance updated = InstanceStore.find(InstanceDetailActivity.this, instanceId);
                    if (updated != null) {
                        String bpName = GuestConfigLogic.BASE_PROFILE_CLI.equals(updated.effectiveBaseProfile())
                            ? I18n.t(S.inst_base_cli_short) : I18n.t(S.inst_base_desktop_short);
                        UiKit.styledConfirmDialog(InstanceDetailActivity.this, p,
                            I18n.t(S.inst_base_rebuild_title),
                            I18n.t(S.inst_base_rebuild_msg, bpName),
                            I18n.t(S.inst_base_rebuild_btn), false,
                            () -> installRuntimeBase(updated));
                    }
                }
            }
        });
    }

    private void installRuntimeBase(Instance inst) {
        runProgress(I18n.t(S.inst_runtime_updating),
            (cancel, l) -> InstanceProvisioner.installRuntimeBase(getApplicationContext(), inst, cancel, l), () -> {
            AppCatalog.invalidate(inst.id);
            iconMap.clear();
            refreshHero();
            scanApps(true);
            Toast.makeText(this, I18n.t(S.inst_runtime_updated), Toast.LENGTH_SHORT).show();
        });
    }

    private void updateManagedBase(Instance inst) {
        AsyncActionRunner.runWithProgress(this, p, I18n.t(S.inst_base_updating), I18n.t(S.common_preparing), true,
            I18n.t(S.inst_op_failed_short),
            (cancel, l) -> InstanceProvisioner.updateManagedBase(getApplicationContext(), inst, cancel, l),
            () -> {
                AppCatalog.invalidate(inst.id);
                iconMap.clear();
                refreshHero();
                scanApps(true);
                Toast.makeText(this, I18n.t(S.inst_base_updated), Toast.LENGTH_SHORT).show();
            }, null, null);
    }

    private void confirmReset(Instance inst) {
        UiKit.styledConfirmDialog(this, p, I18n.t(S.inst_reset_title, inst.name),
            I18n.t(S.inst_reset_msg), I18n.t(S.common_reset), true, () -> {
                LinuxService.stopInstance(this, inst.id);
                runProgress(I18n.t(S.inst_resetting), (cancel, l) -> {
                    waitStopped(inst.id);
                    InstanceProvisioner.reinstallInstance(getApplicationContext(), inst, l);
                }, () -> {
                    AppCatalog.invalidate(inst.id);
                    iconMap.clear();
                    refreshHero();
                    scanApps(true);
                });
            });
    }

    private void confirmDelete(Instance inst) {
        UiKit.styledConfirmDialog(this, p, I18n.t(S.inst_delete_title, inst.name),
            I18n.t(S.inst_delete_msg), I18n.t(S.common_delete), true, () -> {
                LinuxService.stopInstance(this, inst.id);
                runProgress(I18n.t(S.inst_deleting), (cancel, l) -> {
                    l.onStage(I18n.t(S.inst_deleting_stage), 30);
                    waitStopped(inst.id);
                    SharedNixStore.removeInstanceNixRoots(getApplicationContext(), inst.id);
                    PosixFs.deleteRecursive(inst.rootfsDir());
                    InstanceStore.remove(getApplicationContext(), inst.id);
                    AppCatalog.invalidate(inst.id);
                    l.onStage(I18n.t(S.inst_deleted_stage), 100);
                }, () -> {
                    ReliabilityMonitor.markPendingPostDeleteGc(inst.name);
                    finish();
                });
            });
    }

    private static void waitStopped(String instId) {
        for (int i = 0; i < 30 && LinuxService.isRunning(instId); i++) {
            try { Thread.sleep(100); } catch (InterruptedException ignored) { break; }
        }
    }

    private void runProgress(String title, AsyncActionRunner.VoidProgressTask body, Runnable onDone) {
        AsyncActionRunner.runWithProgress(this, p, title, I18n.t(S.common_preparing), false,
            I18n.t(S.inst_op_failed_short), body, onDone, null, null);
    }

    private void showApplyTemplateDialog(Instance inst) {
        List<TemplateLogic.TemplateSpec> all = TemplateStore.listAll(this);
        SelectionDialog.Builder sb = SelectionDialog.builder(this, p, I18n.t(S.inst_menu_apply_tpl))
            .secondaryAction(I18n.t(S.inst_manage_templates), () -> startActivity(new Intent(this, TemplatesActivity.class)));
        for (TemplateLogic.TemplateSpec spec : all) {
            String sub = TemplateLogic.formatPackageSummary(spec)
                + (!spec.description.isEmpty() ? ("\n" + spec.description) : "");
            sb.addOption(spec.id, spec.name, sub);
        }
        sb.onSelectIndex(idx -> TemplateApplyHelper.applyWithResult(this, p, inst, all.get(idx), false, applied -> {
            if (!applied) return;
            AppCatalog.invalidate(inst.id);
            iconMap.clear();
            refreshHero();
            scanApps(true);
        })).show();
    }

    @SuppressWarnings("deprecation")
    private void startExportInstanceConfig(Instance inst) {
        try {
            startActivityForResult(
                ConfigTransferHelper.createExportDocumentIntent(ConfigBundleLogic.suggestInstanceFilename(inst.id)),
                REQ_EXPORT_INSTANCE);
        } catch (Throwable e) {
            Toast.makeText(this, I18n.t(S.setsec_backup_no_picker), Toast.LENGTH_LONG).show();
        }
    }

    @SuppressWarnings("deprecation")
    private void showImportConfigDialog(Instance inst) {
        SelectionDialog.builder(this, p, I18n.t(S.setsec_backup_inst_import_menu))
            .addOption("file", I18n.t(S.setsec_backup_inst_import_from_file),
                I18n.t(S.setsec_backup_inst_import_from_file_sub))
            .addOption("url", I18n.t(S.setsec_backup_inst_import_from_url),
                I18n.t(S.setsec_backup_inst_import_from_url_sub))
            .onSelect(opt -> {
                if ("file".equals(opt.key)) {
                    try {
                        startActivityForResult(
                            ConfigTransferHelper.createOpenDocumentIntent(false), REQ_IMPORT_CONFIG);
                    } catch (Throwable e) {
                        Toast.makeText(this, I18n.t(S.setsec_backup_no_picker), Toast.LENGTH_LONG).show();
                    }
                } else {
                    ConfigTransferHelper.showUrlInputDialog(this, p, false, "", inst, this::refreshAfterConfigImport);
                }
            })
            .show();
    }

    private void refreshAfterConfigImport() {
        Instance cur = InstanceStore.find(this, instanceId);
        if (cur == null || !isAlive()) return;
        AppCatalog.invalidate(cur.id);
        iconMap.clear();
        refreshHero();
        scanApps(true);
    }

    @SuppressWarnings("deprecation")
    private void openInstanceTurnip(Instance inst) {
        startActivityForResult(TurnipActivity.intent(this, false, inst.id), REQ_IMPORT_TURNIP);
    }

    @SuppressWarnings("deprecation")
    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == REQ_IMPORT_TURNIP && res == RESULT_OK) {
            gpuVariantMismatch = TurnipLogic.VariantMismatch.NONE;
            refreshHero();
            refreshGpuMismatchAsync();
        } else if (req == REQ_EXPORT_INSTANCE && res == RESULT_OK && data != null && data.getData() != null) {
            Instance cur = InstanceStore.find(this, instanceId);
            if (cur != null) ConfigTransferHelper.exportInstanceShare(this, p, cur, data.getData());
        } else if (req == REQ_IMPORT_CONFIG && res == RESULT_OK && data != null && data.getData() != null) {
            Instance cur = InstanceStore.find(this, instanceId);
            ConfigTransferHelper.importFromUri(this, p, data.getData(), cur, this::refreshAfterConfigImport);
        }
    }

    private void openStoragePermissionSettings() {
        pendingStorageCheck = !SystemSettingsIntents.hasAllFilesAccess(this);
        SystemSettingsIntents.openAllFilesAccessSettings(this, REQ_STORAGE);
    }

    @Override
    public void onRequestPermissionsResult(int req, String[] perms, int[] grants) {
        super.onRequestPermissionsResult(req, perms, grants);
        if (req == REQ_STORAGE) {
            if (pendingStorageCheck) {
                pendingStorageCheck = false;
                if (SystemSettingsIntents.hasAllFilesAccess(this)) {
                    Toast.makeText(this, I18n.t(S.main_storage_granted_legacy), Toast.LENGTH_SHORT).show();
                } else {
                    Toast.makeText(this, I18n.t(S.main_storage_denied_legacy), Toast.LENGTH_LONG).show();
                }
            }
            refreshHero();
        }
    }

    private void openAppDetailsSettings() {
        try {
            startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:" + getPackageName())));
        } catch (Throwable ignored) {}
    }
}
