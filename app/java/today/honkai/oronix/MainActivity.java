package today.honkai.oronix;

import android.content.Context;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Insets;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import today.honkai.oronix.core.ComponentHubLogic;
import today.honkai.oronix.core.GuestConfigLogic;
import today.honkai.oronix.core.MirrorLogic;
import today.honkai.oronix.core.PrefsStore;
import today.honkai.oronix.core.SystemSettingsIntents;
import today.honkai.oronix.core.UpdateManifestLogic;
import today.honkai.oronix.display.ExternalDisplayController;
import today.honkai.oronix.display.WindowTaskMatcher;
import today.honkai.oronix.distro.Instance;
import today.honkai.oronix.distro.InstanceProvisioner;
import today.honkai.oronix.distro.InstanceStore;
import today.honkai.oronix.distro.SharedNixStore;
import today.honkai.oronix.gpu.GpuCatalogLogic;
import today.honkai.oronix.gpu.GpuDeviceProbe;
import today.honkai.oronix.gpu.TurnipActivity;
import today.honkai.oronix.gpu.TurnipLogic;
import today.honkai.oronix.gpu.TurnipRepo;
import today.honkai.oronix.gpu.TurnipStore;
import today.honkai.oronix.platform.CastServer;
import today.honkai.oronix.platform.ReliabilityMonitor;
import today.honkai.oronix.platform.ReliabilityUi;
import today.honkai.oronix.platform.UpdateHubStore;
import today.honkai.oronix.portal.PortalBridge;
import today.honkai.oronix.store.NixGcHelper;
import today.honkai.oronix.store.SourcesActivity;
import today.honkai.oronix.store.StorePrefs;
import today.honkai.oronix.template.ConfigSyncStore;
import today.honkai.oronix.template.TemplateLogic;
import today.honkai.oronix.template.TemplateStore;
import today.honkai.oronix.template.TemplatesActivity;
import today.honkai.oronix.ui.AsyncActionRunner;
import today.honkai.oronix.ui.ComponentsActivity;
import today.honkai.oronix.ui.CreateInstanceActivity;
import today.honkai.oronix.ui.FormBuilder;
import today.honkai.oronix.ui.GuideBanners;
import today.honkai.oronix.ui.InstanceDetailActivity;
import today.honkai.oronix.ui.LogActivity;
import today.honkai.oronix.ui.MirrorsActivity;
import today.honkai.oronix.ui.OronixActivity;
import today.honkai.oronix.ui.RunningTasksDialog;
import today.honkai.oronix.ui.SelectionDialog;
import today.honkai.oronix.ui.SettingsSearchLogic;
import today.honkai.oronix.ui.SettingsSectionActivity;
import today.honkai.oronix.ui.UiKit;

public final class MainActivity extends OronixActivity {
    private static final int REQ_STORAGE = 303;
    private static final String STATE_TAB = "active_tab";
    private static final String STATE_SEARCH_QUERY = "settings_search_query";

    private int activeTab = 0;
    private int lastCols = 1;
    private TextView topTitle;
    private ImageView topAddBtn;
    private ScrollView scrollView;
    private FrameLayout scrollHost;
    private String settingsSearchQuery = "";
    private LinearLayout settingsTabRoot;
    private EditText settingsSearchEt;
    private ImageView settingsSearchClearBtn;
    private LinearLayout settingsListHost;
    private List<SettingsSearchLogic.Entry> settingsSearchCatalog;
    private int settingsCatalogI18nVer = -1;
    private final LinearLayout[] navItems = new LinearLayout[2];
    private final ImageView[] navIcons = new ImageView[2];
    private final TextView[] navLabels = new TextView[2];
    private View settingsNavBadge;
    private final Runnable stateListener = this::renderCurrentTab;
    private final Consumer<ReliabilityMonitor.Incident> incidentListener = inc -> {
        if (isAlive() && activeTab == 0) renderCurrentTab();
    };
    private final WaylandServer.WindowListener winListener = new WaylandServer.WindowListener() {
        @Override public void onWindowOpened(int winId, String title, String appId, String instanceId) {}
        @Override public void onWindowClosed(int winId) {}
        @Override public void onWindowChanged(int winId) {
            if (isAlive()) renderCurrentTab();
        }
    };
    private final ExternalDisplayController.ExternalDisplayListener extDisplayListener = () -> {
        if (isAlive()) renderCurrentTab();
    };
    private boolean resumed = false;
    private final Runnable gamepadListener = () -> {
        if (resumed && isAlive() && activeTab == 1) {
            renderCurrentTab();
        }
    };
    private final Runnable castStatusListener = () -> {
        if (resumed && isAlive()) {
            renderCurrentTab();
        }
    };
    private final Runnable updateHubListener = () -> {
        if (resumed && isAlive()) {
            refreshSettingsTabBadge();
            renderCurrentTab();
        }
    };

    private GpuCatalogLogic.DeviceMatchResult deviceMatch;
    private boolean gpuProbeStarted;
    private boolean pendingStorageCheck;
    private boolean pendingBatteryCheck;

    @Override
    protected boolean needsRecreateOnConfigChange(Configuration newConfig) {
        return UiKit.gridColumns(this) != lastCols;
    }

    @Override
    protected void onOronixConfigurationChanged(Configuration newConfig) {
        if (activeTab == 1 && getWindow() != null) {
            getWindow().getDecorView().post(() -> {
                if (isAlive() && activeTab == 1) {
                    refreshSettingsColumnPadding();
                    renderCurrentTab();
                }
            });
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (savedInstanceState != null) {
            activeTab = Math.min(1, Math.max(0, savedInstanceState.getInt(STATE_TAB, 0)));
            String savedQuery = savedInstanceState.getString(STATE_SEARCH_QUERY, "");
            settingsSearchQuery = savedQuery != null ? savedQuery : "";
        }
        lastCols = UiKit.gridColumns(this);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(p.bg);
        root.setFocusableInTouchMode(true);

        /* --- Top Header Bar --- */
        FrameLayout topBar = new FrameLayout(this);
        topBar.setMinimumHeight(dp(52));

        topTitle = UiKit.text(this, "Oronix", 19f, p.textPrimary, UiKit.SANS_BOLD);
        FrameLayout.LayoutParams tlp = new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER);
        topBar.addView(topTitle, tlp);

        topAddBtn = UiKit.iconButton(this, p, R.drawable.ic_add, p.textPrimary, I18n.t(S.common_create));
        FrameLayout.LayoutParams alp = new FrameLayout.LayoutParams(dp(40), dp(40), Gravity.END | Gravity.CENTER_VERTICAL);
        alp.setMarginEnd(dp(10));
        topAddBtn.setOnClickListener(v -> openCreateInstance());
        topBar.addView(topAddBtn, alp);

        root.addView(topBar, UiKit.lpMatchWrap(this, 0, 0));

        /* --- Scrollable Content --- */
        scrollView = new ScrollView(this);
        scrollView.setClipToPadding(false);
        scrollView.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
        scrollHost = new FrameLayout(this);
        scrollView.addView(scrollHost, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(scrollView, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        /* --- Bottom Navigation Bar --- */
        LinearLayout navWrap = new LinearLayout(this);
        navWrap.setOrientation(LinearLayout.VERTICAL);
        navWrap.setBackgroundColor(p.navBg);
        navWrap.addView(UiKit.hairline(this, p, 0));

        LinearLayout navRow = new LinearLayout(this);
        navRow.setOrientation(LinearLayout.HORIZONTAL);
        navRow.setGravity(Gravity.CENTER_VERTICAL);
        navRow.setMinimumHeight(dp(58));
        String[] labels = { I18n.t(S.main_tab_home), I18n.t(S.main_tab_settings) };
        for (int i = 0; i < 2; i++) {
            int idx = i;
            LinearLayout item = new LinearLayout(this);
            item.setOrientation(LinearLayout.VERTICAL);
            item.setGravity(Gravity.CENTER);
            item.setClickable(true);
            item.setFocusable(true);
            item.setBackground(UiKit.rippleRound(this, Color.TRANSPARENT, p.surfacePressed, 12f));
            item.setPadding(0, dp(7), 0, dp(6));
            item.setOnClickListener(v -> selectTab(idx));

            FrameLayout iconHost = new FrameLayout(this);
            ImageView iv = new ImageView(this);
            iconHost.addView(iv, new FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER));
            if (i == 1) {
                View dot = new View(this);
                dot.setBackground(UiKit.roundRect(this, p.accent, 999f));
                dot.setVisibility(View.GONE);
                FrameLayout.LayoutParams dlp = new FrameLayout.LayoutParams(
                    dp(7), dp(7), Gravity.TOP | Gravity.END);
                dlp.setMarginEnd(dp(1));
                iconHost.addView(dot, dlp);
                settingsNavBadge = dot;
            }
            item.addView(iconHost, new LinearLayout.LayoutParams(dp(30), dp(22)));

            TextView tv = UiKit.text(this, labels[i], 11f, p.textTertiary, UiKit.SANS_MED);
            tv.setGravity(Gravity.CENTER);
            tv.setPadding(0, dp(3), 0, 0);
            item.addView(tv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            navItems[i] = item;
            navIcons[i] = iv;
            navLabels[i] = tv;
            navRow.addView(item, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));
        }
        LinearLayout.LayoutParams nrlp = new LinearLayout.LayoutParams(
            Math.min(dp(560), getResources().getDisplayMetrics().widthPixels), ViewGroup.LayoutParams.WRAP_CONTENT);
        nrlp.gravity = Gravity.CENTER_HORIZONTAL;
        navWrap.addView(navRow, nrlp);
        root.addView(navWrap, UiKit.lpMatchWrap(this, 0, 0));

        setContentView(root);

        applyMainWindowInsets(root, topBar, navWrap);

        selectTab(activeTab);
        refreshSettingsTabBadge();
        syncRecommendedTurnip(true);
        ReliabilityMonitor.inspectPreviousAppExit(this);
    }

    @SuppressWarnings("deprecation")
    private void applyMainWindowInsets(View root, View topBar, View navWrap) {
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            final int left, top, right, barBottom, imeBottom;
            if (Build.VERSION.SDK_INT >= 30) {
                Insets bars = insets.getInsets(
                    WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                Insets ime = insets.getInsets(WindowInsets.Type.ime());
                left = bars.left;
                top = bars.top;
                right = bars.right;
                barBottom = bars.bottom;
                imeBottom = ime.bottom;
            } else {
                left = insets.getSystemWindowInsetLeft();
                top = insets.getSystemWindowInsetTop();
                right = insets.getSystemWindowInsetRight();
                int sysBottom = insets.getSystemWindowInsetBottom();
                barBottom = Math.min(sysBottom, insets.getStableInsetBottom());
                imeBottom = sysBottom > barBottom ? sysBottom : 0;
            }
            int oldNavPadBottom = navWrap.getPaddingBottom();
            int navContentH = navWrap.getHeight() > 0
                ? Math.max(0, navWrap.getHeight() - oldNavPadBottom)
                : dp(58);
            topBar.setPadding(left + dp(4), top + dp(4), right + dp(4), dp(4));
            navWrap.setPadding(left, 0, right, barBottom);
            int navH = navContentH + barBottom;
            int imeOverlap = Math.max(0, imeBottom - navH);
            scrollView.setPadding(left, 0, right, dp(8) + imeOverlap);
            return insets;
        });
        root.requestApplyInsets();
    }

    private boolean isArm64() {
        return "arm64-v8a".equals(InstanceProvisioner.deviceAbi());
    }

    private void syncRecommendedTurnip(boolean allowAsyncProbe) {
        if (!isArm64()) { deviceMatch = null; return; }
        deviceMatch = GpuDeviceProbe.probeMatchFast(this, GpuDeviceProbe.cachedGpuRenderer());
        if (!allowAsyncProbe || gpuProbeStarted
                || (GpuDeviceProbe.isGpuProbed() && TurnipRepo.isVerifiedCatalogMemoWarm())) {
            return;
        }
        gpuProbeStarted = true;
        Context app = getApplicationContext();
        AsyncActionRunner.runAsync(this, () -> {
            String gpu = GpuDeviceProbe.probeGpuRenderer();
            return GpuDeviceProbe.probeMatch(app, gpu);
        }, match -> {
            UpdateHubStore.refreshSnapshotAsync(app);
            if (match != null && (deviceMatch == null
                    || match.supported != deviceMatch.supported
                    || !match.familyId.equals(deviceMatch.familyId)
                    || !match.channelId.equals(deviceMatch.channelId)
                    || !match.quirkIds.equals(deviceMatch.quirkIds))) {
                deviceMatch = match;
                if (activeTab == 0) renderCurrentTab();
            }
        }, null);
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putInt(STATE_TAB, activeTab);
        out.putString(STATE_SEARCH_QUERY, settingsSearchQuery);
    }

    @Override
    protected void onOronixResume() {
        resumed = true;
        LinuxService.addStateListener(stateListener);
        WaylandServer.addWindowListener(winListener);
        ReliabilityMonitor.addIncidentListener(incidentListener);
        ExternalDisplayController.getInstance().ensureMonitoring(this);
        ExternalDisplayController.getInstance().addListener(extDisplayListener);
        GamepadServer.addDeviceListener(gamepadListener);
        CastServer.addStatusListener(castStatusListener);
        UpdateHubStore.addListener(updateHubListener);
        UpdateHubStore.refreshSnapshotAsync(this);
        UpdateHubStore.maybeRunPassiveRefreshAsync(this);
        refreshSettingsTabBadge();
        if (pendingStorageCheck) {
            pendingStorageCheck = false;
            if (SystemSettingsIntents.hasAllFilesAccess(this)) {
                String msg = LinuxService.runningCount() > 0
                    ? I18n.t(S.main_storage_granted_restart)
                    : I18n.t(S.main_storage_granted);
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
            }
        }
        if (pendingBatteryCheck) {
            pendingBatteryCheck = false;
            if (SystemSettingsIntents.isIgnoringBatteryOptimizations(this)) {
                Toast.makeText(this, I18n.t(S.rel_battery_granted_toast), Toast.LENGTH_SHORT).show();
            }
        }
        syncRecommendedTurnip(false);
        LinuxService.syncMicPolicy(this);
        renderCurrentTab();
        NixGcHelper.maybePromptPendingGc(this, p, this::renderCurrentTab);
    }

    @Override
    protected void onOronixPause() {
        unregisterListeners();
    }

    @Override
    protected void onDestroy() {
        unregisterListeners();
        super.onDestroy();
    }

    private void unregisterListeners() {
        resumed = false;
        LinuxService.removeStateListener(stateListener);
        WaylandServer.removeWindowListener(winListener);
        ReliabilityMonitor.removeIncidentListener(incidentListener);
        ExternalDisplayController.getInstance().removeListener(extDisplayListener);
        GamepadServer.removeDeviceListener(gamepadListener);
        CastServer.removeStatusListener(castStatusListener);
        UpdateHubStore.removeListener(updateHubListener);
    }

    private void refreshSettingsTabBadge() {
        if (settingsNavBadge == null) return;
        UpdateHubStore.HubSnapshot snap = UpdateHubStore.getCachedSnapshot();
        boolean show = snap != null && snap.summary.actionableUpdateCount > 0;
        settingsNavBadge.setVisibility(show ? View.VISIBLE : View.GONE);
    }

    private void selectTab(int idx) {
        if (activeTab == 1 && idx != 1) {
            hideKeyboard();
            settingsSearchQuery = "";
            detachSettingsTabViews();
        }
        activeTab = idx;
        int[] offIcons = { R.drawable.ic_home, R.drawable.ic_settings };
        int[] onIcons = { R.drawable.ic_home_filled, R.drawable.ic_settings_filled };
        for (int i = 0; i < 2; i++) {
            boolean sel = i == idx;
            navIcons[i].setImageResource(sel ? onIcons[i] : offIcons[i]);
            navIcons[i].setImageTintList(ColorStateList.valueOf(sel ? p.textPrimary : p.textTertiary));
            navLabels[i].setTextColor(sel ? p.textPrimary : p.textTertiary);
            navLabels[i].setTypeface(sel ? UiKit.SANS_BOLD : UiKit.SANS_MED);
        }
        if (idx == 0) {
            topTitle.setText(I18n.t(S.app_name));
            topAddBtn.setVisibility(View.VISIBLE);
        } else {
            topTitle.setText(I18n.t(S.main_tab_settings));
            topAddBtn.setVisibility(View.GONE);
        }
        scrollView.scrollTo(0, 0);
        renderCurrentTab();
    }

    private void renderCurrentTab() {
        if (activeTab == 0) {
            detachSettingsTabViews();
            scrollHost.removeAllViews();
            scrollHost.addView(buildHomeTab());
            return;
        }
        if (settingsTabRoot == null || settingsTabRoot.getParent() != scrollHost) {
            scrollHost.removeAllViews();
            buildSettingsTabRoot();
            scrollHost.addView(settingsTabRoot);
        }
        renderSettingsList();
    }

    private void detachSettingsTabViews() {
        settingsTabRoot = null;
        settingsSearchEt = null;
        settingsSearchClearBtn = null;
        settingsListHost = null;
    }

    private void hideKeyboard() {
        View target = getCurrentFocus();
        if (target == null) target = settingsSearchEt;
        if (target != null) {
            target.clearFocus();
            InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null && target.getWindowToken() != null) {
                imm.hideSoftInputFromWindow(target.getWindowToken(), 0);
            }
        }
    }

    private void refreshSettingsColumnPadding() {
        if (settingsTabRoot == null) return;
        int swPx = getResources().getDisplayMetrics().widthPixels;
        int maxPx = UiKit.maxContentWidthPx(this, false);
        int side = dp(16) + Math.max(0, (swPx - maxPx) / 2);
        settingsTabRoot.setPadding(side, 0, side, dp(24));
    }

    /* ======================== TAB 0: HOME ======================== */

    private View buildHomeTab() {
        LinearLayout col = UiKit.centeredColumn(this, true);

        List<Instance> instances = InstanceStore.list(this);

        /* Status Banner */
        FrameLayout banner = UiKit.watermarkCard(
            this, p.greenBgStart, p.greenBgEnd, 20f, R.drawable.ic_check_badge, 0, 96, 14, 18, 0.16f);
        banner.setMinimumHeight(dp(64));
        UiKit.FlowLayout bannerInner = UiKit.flowRow(this, 8, 8);
        bannerInner.setPadding(dp(16), dp(14), dp(16), dp(14));

        TurnipLogic.GpuState globalGpu = TurnipStore.classifyGlobalGpu(this, instances);
        String globalFam = TurnipStore.detectGlobalDriverFamily(this, instances);
        String gpuLabel = TurnipLogic.globalGpuBannerLabel(
            globalGpu, WaylandServer.isGpuAvailable(), WaylandServer.gpuShortLabel(this), globalFam);
        String chipText = "Janux · " + I18n.t(S.main_rootless) + " · " + gpuLabel;
        bannerInner.addView(UiKit.metaChip(this, p, chipText, R.drawable.ic_chip, true));
        int running = LinuxService.runningCount();
        int totalItems = RunningTasksDialog.activeItemCount(null);
        String bannerLabel = WindowTaskMatcher.formatBannerRunningLabel(running, totalItems);
        if (!bannerLabel.isEmpty()) {
            bannerInner.addView(
                UiKit.clickablePill(this, bannerLabel, p.greenPill, p.greenPillText, p.greenBtnBg,
                    0, 26, 11.5f, 8f, v -> RunningTasksDialog.show(this, null)));
        }
        banner.addView(bannerInner, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER_VERTICAL));
        banner.setClickable(true);
        banner.setOnClickListener(v -> selectTab(1));
        col.addView(banner, UiKit.lpMatchWrap(this, 4, 0));

        GuideBanners.maybeAddUnsupportedAbiBanner(this, p, col);
        GuideBanners.maybeAddExternalDisplayBanner(this, p, col);
        GuideBanners.maybeAddAquicastBanner(this, p, col);
        maybeAddHomeUpdateBanner(col);
        GuideBanners.maybeAddWsiMissingBanner(this, p, col, UpdateHubStore.getCachedSnapshot());
        ReliabilityUi.maybeAddIncidentCard(this, p, col, this::renderCurrentTab);
        boolean hasStorageGuide = GuideBanners.maybeAddStorageGuide(
            this, p, col, null, this::openStoragePermissionSettings, this::renderCurrentTab);
        boolean hasTurnipGuide = GuideBanners.maybeAddTurnipGuide(
            this, p, col, deviceMatch, instances, this::renderCurrentTab);
        ReliabilityUi.maybeAddBatteryGuide(this, p, col, instances.size(), running,
            hasStorageGuide, hasTurnipGuide, this::openBatterySettings, this::renderCurrentTab);
        if (instances.isEmpty()) {
            addFirstRunEmptyState(col);
            return col;
        }

        col.addView(UiKit.sectionHeader(this, p, I18n.t(S.main_instances_header_count, instances.size())));

        List<View> cards = new ArrayList<>();
        for (Instance inst : instances) cards.add(buildInstanceCard(inst));
        UiKit.addToGrid(this, col, cards, UiKit.gridColumns(this), 12);
        return col;
    }

    private void maybeAddHomeUpdateBanner(LinearLayout col) {
        View banner = ComponentsActivity.buildHomeUpdateBanner(this, p, UpdateHubStore.getCachedSnapshot());
        if (banner != null) col.addView(banner, UiKit.lpMatchWrap(this, 10, 0));
    }

    private void addFirstRunEmptyState(LinearLayout col) {
        List<TemplateLogic.TemplateSpec> quickPresets = TemplateStore.listQuickStartPresets(this, 4);
        if (quickPresets.isEmpty()) {
            col.addView(UiKit.sectionHeader(this, p, I18n.t(S.main_instances_header)));
            col.addView(UiKit.emptyStateCard(this, p, R.drawable.ic_box,
                I18n.t(S.main_empty_title), I18n.t(S.main_empty_sub),
                I18n.t(S.main_create_instance), R.drawable.ic_add, this::openCreateInstance),
                UiKit.lpMatchWrap(this, 0, 0));
            return;
        }

        LinearLayout hero = new LinearLayout(this);
        hero.setOrientation(LinearLayout.HORIZONTAL);
        hero.setGravity(Gravity.CENTER_VERTICAL);
        hero.setPadding(dp(4), dp(18), dp(4), dp(12));
        hero.addView(UiKit.nixBadge(this, p, 42), new LinearLayout.LayoutParams(dp(42), dp(42)));

        LinearLayout heroText = new LinearLayout(this);
        heroText.setOrientation(LinearLayout.VERTICAL);
        heroText.addView(UiKit.text(this, I18n.t(S.main_empty_hero_title), 18f, p.textPrimary, UiKit.SANS_BOLD));
        TextView heroSub = UiKit.text(this, I18n.t(S.main_empty_hero_sub), 13f, p.textSecondary, UiKit.SANS);
        heroSub.setLineSpacing(dp(2), 1f);
        heroSub.setPadding(0, dp(2), 0, 0);
        heroText.addView(heroSub);
        LinearLayout.LayoutParams htlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        htlp.setMarginStart(dp(12));
        hero.addView(heroText, htlp);
        col.addView(hero, UiKit.lpMatchWrap(this, 0, 0));

        List<View> cards = new ArrayList<>(quickPresets.size());
        for (TemplateLogic.TemplateSpec spec : quickPresets) {
            cards.add(buildQuickStartCard(spec));
        }
        UiKit.addToGrid(this, col, cards, UiKit.gridColumns(this), 10);

        LinearLayout moreCard = UiKit.groupedCard(this, p);
        new FormBuilder.CardBuilder(this, p, moreCard)
            .nav(I18n.t(S.main_empty_more_title), I18n.t(S.main_empty_more_sub), this::openCreateInstance);
        col.addView(moreCard, UiKit.lpMatchWrap(this, 12, 0));
    }

    private View buildQuickStartCard(TemplateLogic.TemplateSpec spec) {
        boolean recommended = TemplateLogic.PRESET_ID_STARTER.equals(spec.id);
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(UiKit.rippleRound(this, p.surface, p.surfacePressed, 20f));
        card.setClickable(true);
        card.setFocusable(true);
        card.setPadding(dp(16), dp(14), dp(14), dp(14));
        card.setOnClickListener(v -> openCreateInstance(spec.id));

        LinearLayout topRow = new LinearLayout(this);
        topRow.setOrientation(LinearLayout.HORIZONTAL);
        topRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView titleTv = UiKit.text(this, spec.name, 15.5f, p.textPrimary, UiKit.SANS_BOLD);
        titleTv.setMaxLines(2);
        titleTv.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        tlp.setMarginEnd(dp(8));
        topRow.addView(titleTv, tlp);
        topRow.addView(UiKit.chevron(this, p));
        card.addView(topRow, UiKit.lpMatchWrap(this, 0, 0));

        String tierLabel = TemplateLogic.formatSizeTierLabel(spec.sizeTier);
        if (recommended || !tierLabel.isEmpty()) {
            LinearLayout badges = UiKit.buttonRow(this);
            if (recommended) {
                badges.addView(UiKit.pill(this, I18n.t(S.main_quickstart_recommended),
                    p.accentSoft, p.accentText, 0, 22, 11f, 999f));
            }
            if (!tierLabel.isEmpty()) {
                boolean isLight = TemplateLogic.SIZE_TIER_LIGHT.equals(spec.sizeTier);
                badges.addView(UiKit.pill(this, tierLabel,
                    isLight ? p.greenPill : p.surfaceMuted,
                    isLight ? p.greenPillText : p.textSecondary,
                    0, 22, 11f, 999f),
                    UiKit.lpWrap(this, recommended ? 6 : 0, 0, 0, 0));
            }
            card.addView(badges, UiKit.lpMatchWrap(this, 6, 0));
        }

        if (!spec.description.isEmpty()) {
            TextView descTv = UiKit.text(this, spec.description, 12.5f, p.textSecondary, UiKit.SANS);
            descTv.setMaxLines(3);
            descTv.setEllipsize(TextUtils.TruncateAt.END);
            descTv.setLineSpacing(dp(2), 1f);
            descTv.setPadding(0, dp(8), 0, 0);
            card.addView(descTv);
        }
        return card;
    }

    private View buildInstanceCard(Instance inst) {
        boolean running = LinuxService.isRunning(inst.id);
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(UiKit.rippleRound(this, p.surface, p.surfacePressed, 20f));
        card.setClickable(true);
        card.setFocusable(true);
        card.setPadding(dp(16), dp(16), dp(16), dp(16));
        card.setOnClickListener(v -> openInstanceDetail(inst.id));

        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);

        top.addView(UiKit.nixBadge(this, p, 48), new LinearLayout.LayoutParams(dp(48), dp(48)));

        LinearLayout info = new LinearLayout(this);
        info.setOrientation(LinearLayout.VERTICAL);
        LinearLayout titleRow = new LinearLayout(this);
        titleRow.setOrientation(LinearLayout.HORIZONTAL);
        titleRow.setGravity(Gravity.CENTER_VERTICAL);

        TextView name = UiKit.text(this, inst.name, 16.5f, p.textPrimary, UiKit.SANS_BOLD);
        UiKit.ellipsizeSingle(name);
        name.setMaxWidth(dp(230));
        titleRow.addView(name);
        titleRow.addView(UiKit.statusPill(this, p, running), UiKit.lpWrap(this, 8, 0, 0, 0));
        info.addView(titleRow);

        TextView sub = UiKit.text(this, inst.distroLabel() + "  ·  " + inst.id, 12.5f, p.textSecondary, UiKit.SANS);
        UiKit.ellipsizeSingle(sub);
        sub.setPadding(0, dp(3), 0, 0);
        info.addView(sub);

        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        ilp.setMarginStart(dp(12));
        top.addView(info, ilp);
        card.addView(top);

        LinearLayout bottom = new LinearLayout(this);
        bottom.setOrientation(LinearLayout.HORIZONTAL);
        bottom.setGravity(Gravity.CENTER_VERTICAL);

        UiKit.FlowLayout chips = UiKit.flowRow(this, 6, 6);
        TurnipLogic.GpuState gpuState = TurnipStore.classifyInstanceGpu(this, inst);
        String instFam = TurnipStore.detectInstanceDriverFamily(this, inst);
        chips.addView(UiKit.clickableGpuChip(
            this, p, TurnipLogic.gpuBadgeLabel(gpuState, instFam), false,
            TurnipLogic.isGpuStateActionNeeded(gpuState),
            gpuState == TurnipLogic.GpuState.HOST_FAILED,
            v -> openInstanceGpuDriver(inst, gpuState)));
        if (running) {
            int active = RunningTasksDialog.activeItemCount(inst.id);
            if (active > 0) {
                chips.addView(UiKit.clickableMetaChip(this, p,
                    WindowTaskMatcher.formatInstanceChipLabel(active, false), R.drawable.ic_apps, false,
                    v -> RunningTasksDialog.show(this, inst.id)));
            } else {
                chips.addView(UiKit.metaChip(this, p, I18n.t(S.common_ready), R.drawable.ic_apps, false));
            }
        } else if (inst.cachedAppCount > 0) {
            chips.addView(UiKit.metaChip(this, p,
                I18n.p(S.main_app_count_one, S.main_app_count_other, inst.cachedAppCount), R.drawable.ic_apps, false));
        } else {
            chips.addView(UiKit.metaChip(this, p, InstanceProvisioner.deviceAbi(), R.drawable.ic_chip, false));
        }
        bottom.addView(chips, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        LinearLayout cta;
        if (running) {
            cta = UiKit.tonalButton(this, I18n.t(S.common_stop), R.drawable.ic_power, p.surfaceMuted, p.textPrimary, p.surfacePressed);
            cta.setOnClickListener(v -> LinuxService.stopInstance(this, inst.id));
        } else {
            cta = UiKit.tonalButton(this, I18n.t(S.common_start), R.drawable.ic_play, p.accentSoft, p.accentText, p.accentPressed);
            cta.setOnClickListener(v -> LinuxService.startInstance(this, inst.id));
        }
        bottom.addView(cta, UiKit.lpWrap(this, 8, 0, 0, 0));
        card.addView(bottom, UiKit.lpMatchWrap(this, 14, 0));
        return card;
    }

    private String extDisplaySummary() {
        if (ExternalDisplayController.isProjecting()) return I18n.t(S.ext_status_projecting);
        if (ExternalDisplayController.getInstance().hasAvailableDisplay()) return I18n.t(S.ext_status_connected);
        return SettingsSectionActivity.extResolutionShortLabel(PrefsStore.getExtResolution(this));
    }

    private String aquicastSummary() {
        if (!CastServer.isRunning()) return I18n.t(S.common_disabled);
        int count = CastServer.connectedClientCount();
        if (count > 1) return I18n.t(S.setsec_cast_state_connected_multi, count);
        return count > 0
            ? I18n.t(S.setsec_cast_state_connected)
            : I18n.t(S.setsec_cast_state_listening, CastServer.activePort());
    }

    private void openStoragePermissionSettings() {
        pendingStorageCheck = !SystemSettingsIntents.hasAllFilesAccess(this);
        SystemSettingsIntents.openAllFilesAccessSettings(this, REQ_STORAGE);
    }

    private void openBatterySettings() {
        pendingBatteryCheck = !SystemSettingsIntents.isIgnoringBatteryOptimizations(this);
        SystemSettingsIntents.openBatteryOptimizationSettings(this);
    }

    private void openInstanceDetail(String instId) {
        Intent i = new Intent(this, InstanceDetailActivity.class);
        i.putExtra(InstanceDetailActivity.EXTRA_INSTANCE_ID, instId);
        startActivity(i);
    }

    private void openInstanceGpuDriver(Instance inst, TurnipLogic.GpuState gpuState) {
        if (TurnipLogic.gpuBadgeClickTarget(gpuState) == TurnipLogic.GpuBadgeTarget.HOST_DRIVER) {
            startActivity(TurnipActivity.intent(this, true, null));
        } else {
            startActivity(TurnipActivity.intent(this, false, inst.id));
        }
    }

    private void openCreateInstance() {
        openCreateInstance(null);
    }

    private void openCreateInstance(String presetId) {
        MirrorLogic.RuntimeAbiStatus abi = InstanceProvisioner.runtimeAbiStatus(this);
        if (!abi.isSupported()) {
            InstanceProvisioner.logDistroEvent("", "Blocked createInstance UI on unsupported runtime ABI: "
                + abi.diagnosticWarning());
            UiKit.styledConfirmDialog(this, p, I18n.t(S.main_abi_unsupported_title),
                InstanceProvisioner.unsupportedAbiMessage(this), I18n.t(S.common_ok), false, null);
            return;
        }
        if (presetId != null && !presetId.isEmpty()) {
            startActivity(CreateInstanceActivity.intentWithPreset(this, presetId));
        } else {
            startActivity(new Intent(this, CreateInstanceActivity.class));
        }
    }

    private void openSettingsSection(String section) {
        startActivity(SettingsSectionActivity.intent(this, section));
    }

    /* ======================== TAB 1: SETTINGS ======================== */

    private List<SettingsSearchLogic.Entry> ensureSettingsSearchCatalog() {
        int curVer = I18n.version();
        if (settingsSearchCatalog == null || settingsCatalogI18nVer != curVer) {
            settingsSearchCatalog = SettingsSearchLogic.buildDefaultCatalog(
                Build.VERSION.SDK_INT >= 31, Build.VERSION.SDK_INT >= 33);
            settingsCatalogI18nVer = curVer;
        }
        return settingsSearchCatalog;
    }

    private void buildSettingsTabRoot() {
        ensureSettingsSearchCatalog();
        LinearLayout col = UiKit.centeredColumn(this, false);

        /* Top Search Pill */
        LinearLayout searchBar = new LinearLayout(this);
        searchBar.setOrientation(LinearLayout.HORIZONTAL);
        searchBar.setGravity(Gravity.CENTER_VERTICAL);
        searchBar.setBackground(UiKit.roundRect(this, p.surfaceMuted, 16f));
        searchBar.setMinimumHeight(dp(46));
        searchBar.setPadding(dp(14), dp(4), dp(8), dp(4));
        searchBar.setClickable(true);
        searchBar.setOnClickListener(v -> {
            if (settingsSearchEt == null) return;
            settingsSearchEt.requestFocus();
            InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null) imm.showSoftInput(settingsSearchEt, 0);
        });

        ImageView sIcon = new ImageView(this);
        sIcon.setImageResource(R.drawable.ic_search);
        sIcon.setImageTintList(ColorStateList.valueOf(p.textTertiary));
        searchBar.addView(sIcon, new LinearLayout.LayoutParams(dp(18), dp(18)));

        settingsSearchEt = new EditText(this);
        settingsSearchEt.setBackground(null);
        settingsSearchEt.setSingleLine(true);
        settingsSearchEt.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        settingsSearchEt.setHint(I18n.t(S.main_set_search_hint));
        settingsSearchEt.setHintTextColor(p.textTertiary);
        settingsSearchEt.setTextColor(p.textPrimary);
        settingsSearchEt.setTextSize(14.5f);
        settingsSearchEt.setTypeface(UiKit.SANS);
        settingsSearchEt.setPadding(dp(10), dp(6), dp(6), dp(6));
        if (!settingsSearchQuery.isEmpty()) {
            settingsSearchEt.setText(settingsSearchQuery);
            settingsSearchEt.setSelection(settingsSearchQuery.length());
        }
        settingsSearchEt.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_SEARCH
                    || actionId == EditorInfo.IME_ACTION_DONE
                    || (event != null && event.getKeyCode() == KeyEvent.KEYCODE_ENTER
                        && event.getAction() == KeyEvent.ACTION_DOWN)) {
                hideKeyboard();
                return true;
            }
            return false;
        });
        UiKit.watchText(settingsSearchEt, s -> {
            settingsSearchQuery = s;
            if (settingsSearchClearBtn != null) {
                settingsSearchClearBtn.setVisibility(s.isEmpty() ? View.GONE : View.VISIBLE);
            }
            if (scrollView != null && scrollView.getScrollY() != 0) {
                scrollView.scrollTo(0, 0);
            }
            renderSettingsList();
        });
        searchBar.addView(settingsSearchEt, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        settingsSearchClearBtn = UiKit.iconButton(
            this, p, R.drawable.ic_close, p.textTertiary, I18n.t(S.inst_cd_clear_search));
        settingsSearchClearBtn.setLayoutParams(new LinearLayout.LayoutParams(dp(34), dp(34)));
        settingsSearchClearBtn.setPadding(dp(8), dp(8), dp(8), dp(8));
        settingsSearchClearBtn.setVisibility(settingsSearchQuery.isEmpty() ? View.GONE : View.VISIBLE);
        settingsSearchClearBtn.setOnClickListener(v -> {
            if (settingsSearchEt != null) settingsSearchEt.setText("");
        });
        searchBar.addView(settingsSearchClearBtn);
        col.addView(searchBar, UiKit.lpMatchWrap(this, 4, 10));

        settingsListHost = new LinearLayout(this);
        settingsListHost.setOrientation(LinearLayout.VERTICAL);
        col.addView(settingsListHost, UiKit.lpMatchWrap(this, 0, 0));

        settingsTabRoot = col;
    }

    private void renderSettingsList() {
        if (settingsListHost == null) return;
        settingsListHost.removeAllViews();
        if (!SettingsSearchLogic.normalizeQuery(settingsSearchQuery).isEmpty()) {
            renderSettingsSearchResults();
        } else {
            renderSettingsSections();
        }
    }

    private void renderSettingsSearchResults() {
        List<SettingsSearchLogic.Entry> hits = SettingsSearchLogic.search(
            settingsSearchQuery, ensureSettingsSearchCatalog());
        if (hits.isEmpty()) {
            settingsListHost.addView(
                UiKit.emptyStateCard(this, p, R.drawable.ic_search,
                    I18n.t(S.main_set_search_empty_title), I18n.t(S.main_set_search_empty_sub),
                    null, 0, null),
                UiKit.lpMatchWrap(this, 4, 0));
            return;
        }
        FormBuilder.into(this, p, settingsListHost).card(4, card -> {
            for (SettingsSearchLogic.Entry hit : hits) {
                card.nav(
                    hit.title,
                    SettingsSearchLogic.formatBreadcrumb(hit.groupTitle, hit.subtitle),
                    () -> openSettingsSearchTarget(hit.targetId));
            }
        });
    }

    private void showThemePickerDialog() {
        String curTheme = PrefsStore.getTheme(this);
        SelectionDialog.builder(this, p, I18n.t(S.main_set_theme))
            .addOption(PrefsStore.THEME_SYSTEM, I18n.t(S.common_follow_system), null)
            .addOption(PrefsStore.THEME_LIGHT, I18n.t(S.distro_theme_light), null)
            .addOption(PrefsStore.THEME_DARK, I18n.t(S.distro_theme_dark), null)
            .selectedKey(curTheme)
            .onSelect(opt -> {
                if (opt == null || opt.key.equals(curTheme)) return;
                PrefsStore.setTheme(this, opt.key);
                PortalBridge.notifyThemeChanged(this, null);
                recreate();
            })
            .show();
    }

    private void openAllLogs() {
        Intent i = new Intent(this, LogActivity.class);
        i.putExtra(LogActivity.EXTRA_INSTANCE_ID, "");
        startActivity(i);
    }

    private void confirmRestartWayland() {
        if (!WaylandServer.isRunning()) {
            Toast.makeText(this, I18n.t(S.main_wl_not_running), Toast.LENGTH_SHORT).show();
            return;
        }
        UiKit.styledConfirmDialog(this, p, I18n.t(S.main_restart_wl_title),
            I18n.t(S.main_restart_wl_msg),
            I18n.t(S.main_restart_btn), true, () -> {
                WaylandServer.restart(this);
                renderCurrentTab();
            });
    }

    private void openSettingsSearchTarget(String targetId) {
        if (targetId == null) return;
        hideKeyboard();
        switch (targetId) {
            case SettingsSearchLogic.TARGET_THEME:
                showThemePickerDialog();
                break;
            case SettingsSearchLogic.TARGET_APP_LANG:
                openSettingsSection(SettingsSectionActivity.SECTION_APP_LANG);
                break;
            case SettingsSearchLogic.TARGET_STATUS_BAR:
                openSettingsSection(SettingsSectionActivity.SECTION_STATUS_BAR);
                break;
            case SettingsSearchLogic.TARGET_CUTOUT:
                openSettingsSection(SettingsSectionActivity.SECTION_CUTOUT);
                break;
            case SettingsSearchLogic.TARGET_EXT_DISPLAY:
                openSettingsSection(SettingsSectionActivity.SECTION_EXT_DISPLAY);
                break;
            case SettingsSearchLogic.TARGET_AQUICAST:
                openSettingsSection(SettingsSectionActivity.SECTION_AQUICAST);
                break;
            case SettingsSearchLogic.TARGET_INPUT_CONTROLS:
                openSettingsSection(SettingsSectionActivity.SECTION_INPUT_CONTROLS);
                break;
            case SettingsSearchLogic.TARGET_KEYBINDINGS:
                openSettingsSection(SettingsSectionActivity.SECTION_KEYBINDINGS);
                break;
            case SettingsSearchLogic.TARGET_IME_MODE:
                openSettingsSection(SettingsSectionActivity.SECTION_IME_MODE);
                break;
            case SettingsSearchLogic.TARGET_BACK_MODE:
                openSettingsSection(SettingsSectionActivity.SECTION_BACK_MODE);
                break;
            case SettingsSearchLogic.TARGET_GAMEPAD:
                openSettingsSection(SettingsSectionActivity.SECTION_GAMEPAD);
                break;
            case SettingsSearchLogic.TARGET_BINDS:
                openSettingsSection(SettingsSectionActivity.SECTION_BINDS);
                break;
            case SettingsSearchLogic.TARGET_LANG:
                openSettingsSection(SettingsSectionActivity.SECTION_LANG);
                break;
            case SettingsSearchLogic.TARGET_NETWORK:
                openSettingsSection(SettingsSectionActivity.SECTION_NETWORK);
                break;
            case SettingsSearchLogic.TARGET_FILE_DIALOG:
                openSettingsSection(SettingsSectionActivity.SECTION_FILE_DIALOG);
                break;
            case SettingsSearchLogic.TARGET_TEMPLATES:
                startActivity(new Intent(this, TemplatesActivity.class));
                break;
            case SettingsSearchLogic.TARGET_MIRRORS:
                startActivity(new Intent(this, MirrorsActivity.class));
                break;
            case SettingsSearchLogic.TARGET_SOURCES:
                startActivity(new Intent(this, SourcesActivity.class));
                break;
            case SettingsSearchLogic.TARGET_STORAGE:
                openSettingsSection(SettingsSectionActivity.SECTION_STORAGE);
                break;
            case SettingsSearchLogic.TARGET_BACKUP:
                openSettingsSection(SettingsSectionActivity.SECTION_BACKUP);
                break;
            case SettingsSearchLogic.TARGET_GPU_DRIVERS:
            case SettingsSearchLogic.TARGET_GUEST_TURNIP:
            case SettingsSearchLogic.TARGET_HOST_TURNIP:
                startActivity(TurnipActivity.intent(this, false, null));
                break;
            case SettingsSearchLogic.TARGET_COMPONENTS:
                startActivity(ComponentsActivity.intent(this));
                break;
            case SettingsSearchLogic.TARGET_USB:
                openSettingsSection(SettingsSectionActivity.SECTION_USB);
                break;
            case SettingsSearchLogic.TARGET_UPDATES:
                openSettingsSection(SettingsSectionActivity.SECTION_UPDATES);
                break;
            case SettingsSearchLogic.TARGET_HUD:
                openSettingsSection(SettingsSectionActivity.SECTION_HUD);
                break;
            case SettingsSearchLogic.TARGET_COMPAT:
                openSettingsSection(SettingsSectionActivity.SECTION_COMPAT);
                break;
            case SettingsSearchLogic.TARGET_VK_ICD:
                openSettingsSection(SettingsSectionActivity.SECTION_VK_ICD);
                break;
            case SettingsSearchLogic.TARGET_TASKS: {
                RunningTasksDialog.Snapshot snap = RunningTasksDialog.collectSnapshot(null);
                if (LinuxService.runningCount() > 0 || snap.totalCount() > 0) {
                    RunningTasksDialog.show(this, null);
                } else {
                    Toast.makeText(this, I18n.t(S.desktop_status_idle), Toast.LENGTH_SHORT).show();
                }
                break;
            }
            case SettingsSearchLogic.TARGET_AUDIO:
                openSettingsSection(SettingsSectionActivity.SECTION_AUDIO);
                break;
            case SettingsSearchLogic.TARGET_PERMISSIONS:
                openSettingsSection(SettingsSectionActivity.SECTION_PERMISSIONS);
                break;
            case SettingsSearchLogic.TARGET_RELIABILITY:
                openSettingsSection(SettingsSectionActivity.SECTION_RELIABILITY);
                break;
            case SettingsSearchLogic.TARGET_LOGS:
                openAllLogs();
                break;
            case SettingsSearchLogic.TARGET_RESTART_WL:
                confirmRestartWayland();
                break;
            case SettingsSearchLogic.TARGET_ABOUT:
                openSettingsSection(SettingsSectionActivity.SECTION_ABOUT);
                break;
            default:
                break;
        }
    }

    private void renderSettingsSections() {
        String[] themeKeys = { PrefsStore.THEME_SYSTEM, PrefsStore.THEME_LIGHT, PrefsStore.THEME_DARK };
        String[] themeLabels = { I18n.t(S.common_follow_system), I18n.t(S.distro_theme_light), I18n.t(S.distro_theme_dark) };
        String curTheme = PrefsStore.getTheme(this);
        int themeSel = 0;
        for (int i = 0; i < themeKeys.length; i++) if (themeKeys[i].equals(curTheme)) themeSel = i;
        final int initThemeSel = themeSel;

        String cutHint = UiKit.detectCutoutHint(this);
        String cutSub = cutHint.isEmpty() ? null : I18n.t(S.main_set_cutout_cur_short, cutHint);

        String[] defBinds = PrefsStore.parseBinds(PrefsStore.getBindsRaw(this));
        int bindCount = defBinds.length;
        boolean storageGranted = SystemSettingsIntents.hasAllFilesAccess(this);
        boolean defUsesExt = GuestConfigLogic.usesExternalStorageBind(
            defBinds, Environment.getExternalStorageDirectory().getAbsolutePath());
        String bindSub = bindCount == 0 ? I18n.t(S.common_none)
            : (defUsesExt && !storageGranted
                ? I18n.t(S.main_set_binds_need_perm, bindCount)
                : I18n.t(S.main_set_binds_count, bindCount));
        String lang = PrefsStore.getLang(this);
        String proxy = PrefsStore.getProxy(this);
        String netSub = I18n.t(S.main_set_network_sub,
            proxy.isEmpty() ? I18n.t(S.common_follow_system) : proxy,
            PrefsStore.githubMirrorSummaryLabel(this, proxy));
        int tplCount = TemplateStore.listAll(this).size();

        boolean bsCached = InstanceProvisioner.isBootstrapCached(this);
        long nixBytes = SharedNixStore.getCachedSharedNixSize();
        String storageSub = (bsCached
            ? I18n.t(S.main_storage_bs_cached, InstanceStore.formatBytes(InstanceProvisioner.cachedBootstrapTar(this).length()))
            : I18n.t(S.main_storage_bs_uncached))
            + " · "
            + (nixBytes >= 0 ? I18n.t(S.main_storage_nix_size, InstanceStore.formatBytes(nixBytes)) : I18n.t(S.main_storage_nix_gc));

        UpdateHubStore.HubSnapshot hubSnap = UpdateHubStore.getCachedSnapshot();
        int actionableUpd = hubSnap != null ? hubSnap.summary.actionableUpdateCount : 0;
        ComponentHubLogic.ComponentStatus gpuHubSt = hubSnap != null
            ? hubSnap.byId(UpdateManifestLogic.ID_GPU_DRIVER) : null;
        boolean gpuHasUpdate = gpuHubSt != null && gpuHubSt.actionableUpdate && !gpuHubSt.skipped;

        String gpuDriversSub = ComponentsActivity.gpuRowSummary(hubSnap);
        boolean gpuMissingWsi = hubSnap != null && hubSnap.gpuSummary != null
            && hubSnap.gpuSummary.missingWsiInstanceCount > 0;
        String gpuDriversVal = gpuHasUpdate
            ? I18n.t(S.main_set_gpu_update_badge)
            : (gpuMissingWsi ? I18n.t(S.turnip_wsi_missing_pill) : null);

        String componentsSub;
        String componentsVal;
        if (actionableUpd > 0) {
            componentsSub = I18n.p(S.main_set_components_upd_one, S.main_set_components_upd_other, actionableUpd);
            componentsVal = I18n.p(S.main_set_components_upd_short_one, S.main_set_components_upd_short_other, actionableUpd);
        } else {
            componentsSub = I18n.t(S.main_set_components_sub);
            int extInstalled = countInstalledExtensions(hubSnap);
            componentsVal = extInstalled > 0
                ? I18n.p(S.main_set_components_ext_one, S.main_set_components_ext_other, extInstalled)
                : I18n.t(S.main_set_components_up_to_date);
        }

        int runCnt = LinuxService.runningCount();
        RunningTasksDialog.Snapshot snap = RunningTasksDialog.collectSnapshot(null);
        boolean canOpenTasks = runCnt > 0 || snap.totalCount() > 0;
        String connSub = WindowTaskMatcher.formatConnectionStatusSubtitle(
            runCnt, snap.windows.size(), snap.terminalCount(), snap.backgroundApps.size());
        int pendingPerms = SettingsSectionActivity.pendingPermissionsCount(this);

        FormBuilder.into(this, p, settingsListHost)
            /* 1. Appearance */
            .section(I18n.t(S.main_sec_appearance_only), 4, card -> card
                .segmented(I18n.t(S.main_set_theme), themeLabels, initThemeSel, idx -> {
                    PrefsStore.setTheme(this, themeKeys[idx]);
                    PortalBridge.notifyThemeChanged(this, null);
                    recreate();
                })
                .nav(I18n.t(S.main_set_app_lang), null,
                    PrefsStore.appLangLabel(this),
                    () -> openSettingsSection(SettingsSectionActivity.SECTION_APP_LANG)))
            /* 2. Window & Display */
            .section(I18n.t(S.main_sec_window_display), card -> card
                .nav(I18n.t(S.main_set_status_bar), null,
                    PrefsStore.statusBarModeLabel(PrefsStore.getStatusBarMode(this)),
                    () -> openSettingsSection(SettingsSectionActivity.SECTION_STATUS_BAR))
                .nav(I18n.t(S.main_set_cutout), cutSub,
                    PrefsStore.cutoutMaxDpLabel(PrefsStore.getCutoutMaxDp(this)),
                    () -> openSettingsSection(SettingsSectionActivity.SECTION_CUTOUT))
                .nav(I18n.t(S.main_set_ext_display), I18n.t(S.main_set_ext_display_short),
                    extDisplaySummary(),
                    () -> openSettingsSection(SettingsSectionActivity.SECTION_EXT_DISPLAY))
                .nav(I18n.t(S.main_set_aquicast), I18n.t(S.main_set_aquicast_short),
                    aquicastSummary(),
                    () -> openSettingsSection(SettingsSectionActivity.SECTION_AQUICAST)))
            /* 3. Input & Keyboard */
            .section(I18n.t(S.main_sec_input_keyboard), card -> card
                .nav(I18n.t(S.main_set_input_controls), null,
                    PrefsStore.inputControlsSummary(this),
                    () -> openSettingsSection(SettingsSectionActivity.SECTION_INPUT_CONTROLS))
                .nav(I18n.t(S.main_set_keybindings), I18n.t(S.main_set_keybindings_short),
                    SettingsSectionActivity.keybindingsSummary(this),
                    () -> openSettingsSection(SettingsSectionActivity.SECTION_KEYBINDINGS))
                .nav(I18n.t(S.main_set_ime_mode), null,
                    PrefsStore.imeModeLabel(PrefsStore.getImeMode(this)),
                    () -> openSettingsSection(SettingsSectionActivity.SECTION_IME_MODE))
                .nav(I18n.t(S.main_set_back_mode), null,
                    PrefsStore.backModeLabel(PrefsStore.getBackMode(this)),
                    () -> openSettingsSection(SettingsSectionActivity.SECTION_BACK_MODE))
                .nav(I18n.t(S.main_set_gamepad), null,
                    PrefsStore.gamepadSummary(this),
                    () -> openSettingsSection(SettingsSectionActivity.SECTION_GAMEPAD)))
            /* 4. Components, Drivers & Extensions */
            .section(I18n.t(S.main_sec_components_ext), card -> card
                .nav(I18n.t(S.main_set_gpu_drivers), gpuDriversSub, gpuDriversVal,
                    () -> startActivity(TurnipActivity.intent(this, false, null)))
                .nav(I18n.t(S.main_set_components), componentsSub, componentsVal,
                    () -> startActivity(ComponentsActivity.intent(this)))
                .nav(I18n.t(S.main_set_usb), I18n.t(S.main_set_usb_sub),
                    SettingsSectionActivity.usbBridgeSummary(this),
                    () -> openSettingsSection(SettingsSectionActivity.SECTION_USB))
                .nav(I18n.t(S.main_set_hud), null,
                    PrefsStore.isHudEnabled(this)
                        ? PrefsStore.hudPositionLabel(PrefsStore.getHudPosition(this))
                        : I18n.t(S.common_disabled),
                    () -> openSettingsSection(SettingsSectionActivity.SECTION_HUD))
                .nav(I18n.t(S.main_set_compat_render), I18n.t(S.main_set_compat_render_sub),
                    SettingsSectionActivity.compatSummary(this),
                    () -> openSettingsSection(SettingsSectionActivity.SECTION_COMPAT))
                .nav(I18n.t(S.main_set_updates), null,
                    SettingsSectionActivity.updatePolicyShortLabel(this),
                    () -> openSettingsSection(SettingsSectionActivity.SECTION_UPDATES)))
            /* 5. Network, Mirrors & Sources */
            .section(I18n.t(S.main_sec_net_sources), card -> card
                .nav(I18n.t(S.main_set_network), netSub,
                    () -> openSettingsSection(SettingsSectionActivity.SECTION_NETWORK))
                .nav(I18n.t(S.main_set_mirrors_caches), null,
                    PrefsStore.mirrorLabel(this),
                    () -> startActivity(new Intent(this, MirrorsActivity.class)))
                .nav(I18n.t(S.main_set_pkg_tpl_sources), null,
                    StorePrefs.sourcesSummary(this),
                    () -> startActivity(new Intent(this, SourcesActivity.class)))
                .nav(I18n.t(S.main_set_presets_templates),
                    I18n.p(S.main_set_templates_sub_one, S.main_set_templates_sub_other, tplCount),
                    () -> startActivity(new Intent(this, TemplatesActivity.class))))
            /* 6. Instance Defaults & Data */
            .section(I18n.t(S.main_sec_defaults_data), card -> card
                .nav(I18n.t(S.main_set_binds), bindSub,
                    () -> openSettingsSection(SettingsSectionActivity.SECTION_BINDS))
                .nav(I18n.t(S.main_set_lang), null,
                    lang.isEmpty() ? GuestConfigLogic.DEFAULT_LANG : lang,
                    () -> openSettingsSection(SettingsSectionActivity.SECTION_LANG))
                .nav(I18n.t(S.main_set_file_dialog), null,
                    PrefsStore.fileDialogModeLabel(PrefsStore.getFileDialogMode(this)),
                    () -> openSettingsSection(SettingsSectionActivity.SECTION_FILE_DIALOG))
                .nav(I18n.t(S.main_set_storage), storageSub,
                    () -> openSettingsSection(SettingsSectionActivity.SECTION_STORAGE))
                .nav(I18n.t(S.setsec_backup_title), null,
                    ConfigSyncStore.summaryForSettingsRow(this),
                    () -> openSettingsSection(SettingsSectionActivity.SECTION_BACKUP)))
            /* 7. Service, Permissions & About */
            .section(I18n.t(S.main_sec_service_about), card -> {
                if (canOpenTasks) {
                    card.nav(I18n.t(S.main_set_conn_status), connSub, WaylandServer.gpuShortLabel(this),
                        () -> RunningTasksDialog.show(this, null));
                } else {
                    card.info(I18n.t(S.main_set_conn_status), connSub,
                        UiKit.text(this, WaylandServer.gpuShortLabel(this), 13.5f, p.textSecondary, UiKit.SANS_MED));
                }
                card.nav(I18n.t(S.main_set_audio), null,
                        PrefsStore.audioSettingsSummary(this),
                        () -> openSettingsSection(SettingsSectionActivity.SECTION_AUDIO))
                    .nav(I18n.t(S.main_set_permissions),
                        pendingPerms > 0
                            ? I18n.t(S.main_set_permissions_sub_pending, pendingPerms)
                            : I18n.t(S.main_set_permissions_sub_ok),
                        SettingsSectionActivity.permissionsSummary(this),
                        () -> openSettingsSection(SettingsSectionActivity.SECTION_PERMISSIONS))
                    .nav(I18n.t(S.main_set_all_logs), I18n.t(S.main_set_all_logs_short), this::openAllLogs)
                    .action(I18n.t(S.main_set_restart_wl), I18n.t(S.main_set_restart_wl_short), false,
                        this::confirmRestartWayland)
                    .nav(I18n.t(S.main_set_about), I18n.t(S.main_set_about_short),
                        "v" + appVersionName(),
                        () -> openSettingsSection(SettingsSectionActivity.SECTION_ABOUT));
            });
    }

    private static int countInstalledExtensions(UpdateHubStore.HubSnapshot snap) {
        if (snap == null) return 0;
        int cnt = 0;
        String[] extIds = {
            UpdateManifestLogic.ID_KEYBRIDGE,
            UpdateManifestLogic.ID_USBBRIDGE,
            UpdateManifestLogic.ID_AQUICAST
        };
        for (String id : extIds) {
            ComponentHubLogic.ComponentStatus st = snap.byId(id);
            if (st != null && st.installed) cnt++;
        }
        return cnt;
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
            renderCurrentTab();
        }
    }
}
