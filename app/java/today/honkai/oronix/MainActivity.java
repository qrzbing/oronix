package today.honkai.oronix;

import android.Manifest;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Color;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Process;
import android.system.Os;
import android.system.StructUtsname;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import today.honkai.oronix.core.GuestConfigLogic;
import today.honkai.oronix.core.MirrorLogic;
import today.honkai.oronix.core.PrefsStore;
import today.honkai.oronix.core.SystemSettingsIntents;
import today.honkai.oronix.display.ExternalDisplayController;
import today.honkai.oronix.display.WindowTaskMatcher;
import today.honkai.oronix.distro.FlakeAssetSync;
import today.honkai.oronix.distro.Instance;
import today.honkai.oronix.distro.InstanceProvisioner;
import today.honkai.oronix.distro.InstanceStore;
import today.honkai.oronix.distro.SharedNixStore;
import today.honkai.oronix.gpu.GpuDeviceProbe;
import today.honkai.oronix.gpu.TurnipActivity;
import today.honkai.oronix.gpu.TurnipLogic;
import today.honkai.oronix.gpu.TurnipStore;
import today.honkai.oronix.platform.CastServer;
import today.honkai.oronix.platform.ReliabilityMonitor;
import today.honkai.oronix.platform.ReliabilityUi;
import today.honkai.oronix.portal.PortalBridge;
import today.honkai.oronix.store.NixGcHelper;
import today.honkai.oronix.store.SourcesActivity;
import today.honkai.oronix.store.StorePrefs;
import today.honkai.oronix.template.ConfigSyncStore;
import today.honkai.oronix.template.TemplateLogic;
import today.honkai.oronix.template.TemplateStore;
import today.honkai.oronix.template.TemplatesActivity;
import today.honkai.oronix.ui.AsyncActionRunner;
import today.honkai.oronix.ui.CreateInstanceActivity;
import today.honkai.oronix.ui.FormBuilder;
import today.honkai.oronix.ui.GuideBanners;
import today.honkai.oronix.ui.InstanceDetailActivity;
import today.honkai.oronix.ui.LogActivity;
import today.honkai.oronix.ui.MirrorsActivity;
import today.honkai.oronix.ui.OronixActivity;
import today.honkai.oronix.ui.RunningTasksDialog;
import today.honkai.oronix.ui.SettingsSectionActivity;
import today.honkai.oronix.ui.UiKit;

public final class MainActivity extends OronixActivity {
    private static final int REQ_NOTIF = 302;
    private static final int REQ_STORAGE = 303;
    private static final String STATE_TAB = "active_tab";

    private int activeTab = 0;
    private int lastCols = 1;
    private TextView topTitle;
    private ImageView topAddBtn;
    private ScrollView scrollView;
    private FrameLayout scrollHost;
    private final LinearLayout[] navItems = new LinearLayout[2];
    private final ImageView[] navIcons = new ImageView[2];
    private final TextView[] navLabels = new TextView[2];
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

    private TurnipLogic.DeviceRecommendation deviceRec = TurnipLogic.DeviceRecommendation.unknown();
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
                if (isAlive() && activeTab == 1) renderCurrentTab();
            });
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (savedInstanceState != null) activeTab = Math.min(1, Math.max(0, savedInstanceState.getInt(STATE_TAB, 0)));
        lastCols = UiKit.gridColumns(this);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(p.bg);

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

            ImageView iv = new ImageView(this);
            item.addView(iv, new LinearLayout.LayoutParams(dp(22), dp(22)));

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

        UiKit.applySystemBarInsets(root, (l, t, r, b) -> {
            topBar.setPadding(l + dp(4), t + dp(4), r + dp(4), dp(4));
            navWrap.setPadding(l, 0, r, b);
            scrollView.setPadding(l, 0, r, dp(8));
        });

        selectTab(activeTab);
        syncRecommendedTurnip(true);
        ReliabilityMonitor.inspectPreviousAppExit(this);
    }

    private boolean isArm64() {
        return "arm64-v8a".equals(InstanceProvisioner.deviceAbi());
    }

    private void syncRecommendedTurnip(boolean allowAsyncProbe) {
        if (!isArm64()) { deviceRec = TurnipLogic.DeviceRecommendation.unknown(); return; }
        deviceRec = GpuDeviceProbe.probeRecommendation(this, GpuDeviceProbe.cachedGpuRenderer());
        List<Instance> instances = InstanceStore.list(this);
        TurnipLogic.HostGpuState hostState = TurnipStore.probeHostGpuState(this);
        boolean hostReady = hostState == TurnipLogic.HostGpuState.READY_IDLE
            || hostState == TurnipLogic.HostGpuState.ACTIVE_DMABUF;
        boolean guestSatisfied = instances.isEmpty()
            || TurnipStore.countInstancesWithGuestTurnip(this, instances) > 0
            || !PrefsStore.getVkIcd(this).isEmpty();
        if (!allowAsyncProbe || gpuProbeStarted || GpuDeviceProbe.isGpuProbed()
            || PrefsStore.isTurnipHintDismissed(this)
            || (hostReady && guestSatisfied)) {
            return;
        }
        gpuProbeStarted = true;
        Context app = getApplicationContext();
        AsyncActionRunner.runAsync(this, () -> {
            String gpu = GpuDeviceProbe.probeGpuRenderer();
            return GpuDeviceProbe.probeRecommendation(app, gpu);
        }, rec -> {
            if (rec != null && (rec.status != deviceRec.status
                    || !rec.family.equals(deviceRec.family)
                    || !rec.variant.equals(deviceRec.variant))) {
                deviceRec = rec;
                if (activeTab == 0) renderCurrentTab();
            }
        }, null);
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putInt(STATE_TAB, activeTab);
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
    }

    private void selectTab(int idx) {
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
        scrollHost.removeAllViews();
        if (activeTab == 0) scrollHost.addView(buildHomeTab());
        else scrollHost.addView(buildSettingsTab());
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
        ReliabilityUi.maybeAddIncidentCard(this, p, col, this::renderCurrentTab);
        boolean hasStorageGuide = GuideBanners.maybeAddStorageGuide(
            this, p, col, null, this::openStoragePermissionSettings, this::renderCurrentTab);
        boolean hasTurnipGuide = GuideBanners.maybeAddTurnipGuide(
            this, p, col, deviceRec, instances, this::renderCurrentTab);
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

    private View buildSettingsTab() {
        LinearLayout col = UiKit.centeredColumn(this, false);

        String[] themeKeys = { PrefsStore.THEME_SYSTEM, PrefsStore.THEME_LIGHT, PrefsStore.THEME_DARK };
        String[] themeLabels = { I18n.t(S.common_follow_system), I18n.t(S.distro_theme_light), I18n.t(S.distro_theme_dark) };
        String curTheme = PrefsStore.getTheme(this);
        int themeSel = 0;
        for (int i = 0; i < themeKeys.length; i++) if (themeKeys[i].equals(curTheme)) themeSel = i;
        final int initThemeSel = themeSel;

        String cutHint = UiKit.detectCutoutHint(this);
        String cutSub = cutHint.isEmpty() ? I18n.t(S.main_set_cutout_sub) : I18n.t(S.main_set_cutout_sub_cur, cutHint);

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

        List<Instance> allInstances = InstanceStore.list(this);
        int guestTurnipCount = TurnipStore.countInstancesWithGuestTurnip(this, allInstances);
        String guestTurnipSub = guestTurnipCount > 0
            ? I18n.t(S.main_set_guest_turnip_count, guestTurnipCount, allInstances.size())
            : I18n.t(S.main_set_guest_turnip_empty);
        String hostGpuMode = PrefsStore.getHostGpuMode(this);
        String hostTurnipInfo = TurnipStore.hostTurnipSummaryWithMeta(this);
        String hostTurnipErr = TurnipStore.hostTurnipBlockedError(this);
        String hostSysVkErr = TurnipStore.hostSysVkBlockedError(this);
        String hostTurnipSub;
        if (GuestConfigLogic.HOST_GPU_MODE_OFF.equals(hostGpuMode)) {
            hostTurnipSub = I18n.t(S.turnip_status_host_off);
        } else if (GuestConfigLogic.HOST_GPU_MODE_SYSTEM.equals(hostGpuMode)) {
            hostTurnipSub = !hostSysVkErr.isEmpty()
                ? I18n.t(S.main_set_turnip_tripped, hostSysVkErr)
                : I18n.t(S.turnip_status_sysvk_ready);
        } else if (!hostTurnipErr.isEmpty()) {
            hostTurnipSub = I18n.t(S.main_set_turnip_tripped, hostTurnipErr);
        } else if (!hostTurnipInfo.isEmpty()) {
            hostTurnipSub = I18n.t(S.main_set_turnip_installed, hostTurnipInfo);
        } else if (GuestConfigLogic.HOST_GPU_MODE_AUTO.equals(hostGpuMode)
                && TurnipStore.isAutoSysVkEligible(this)
                && TurnipStore.hasSystemVulkanFeature(this)) {
            hostTurnipSub = !hostSysVkErr.isEmpty()
                ? I18n.t(S.main_set_turnip_tripped, hostSysVkErr)
                : I18n.t(S.turnip_status_sysvk_ready);
        } else {
            hostTurnipSub = I18n.t(S.main_set_host_turnip_empty);
        }
        String icd = PrefsStore.getVkIcd(this);

        int runCnt = LinuxService.runningCount();
        RunningTasksDialog.Snapshot snap = RunningTasksDialog.collectSnapshot(null);
        boolean canOpenTasks = runCnt > 0 || snap.totalCount() > 0;
        String connSub = WindowTaskMatcher.formatConnectionStatusSubtitle(
            runCnt, snap.windows.size(), snap.terminalCount(), snap.backgroundApps.size());
        StructUtsname uts = Os.uname();
        boolean battIgnored = SystemSettingsIntents.isIgnoringBatteryOptimizations(this);

        FormBuilder.into(this, p, col)
            /* 1. Appearance & Window */
            .section(I18n.t(S.main_sec_appearance), 4, card -> card
                .segmented(I18n.t(S.main_set_theme), themeLabels, initThemeSel, idx -> {
                    PrefsStore.setTheme(this, themeKeys[idx]);
                    PortalBridge.notifyThemeChanged(this, null);
                    recreate();
                })
                .nav(I18n.t(S.main_set_app_lang), I18n.t(S.main_set_app_lang_sub),
                    PrefsStore.appLangLabel(this), () -> openSettingsSection(SettingsSectionActivity.SECTION_APP_LANG))
                .nav(I18n.t(S.main_set_status_bar), I18n.t(S.main_set_status_bar_sub),
                    PrefsStore.statusBarModeLabel(PrefsStore.getStatusBarMode(this)),
                    () -> openSettingsSection(SettingsSectionActivity.SECTION_STATUS_BAR))
                .nav(I18n.t(S.main_set_cutout), cutSub,
                    PrefsStore.cutoutMaxDpLabel(PrefsStore.getCutoutMaxDp(this)),
                    () -> openSettingsSection(SettingsSectionActivity.SECTION_CUTOUT))
                .nav(I18n.t(S.main_set_ime_mode), I18n.t(S.main_set_ime_mode_sub),
                    PrefsStore.imeModeLabel(PrefsStore.getImeMode(this)),
                    () -> openSettingsSection(SettingsSectionActivity.SECTION_IME_MODE))
                .nav(I18n.t(S.main_set_back_mode), I18n.t(S.main_set_back_mode_sub),
                    PrefsStore.backModeLabel(PrefsStore.getBackMode(this)),
                    () -> openSettingsSection(SettingsSectionActivity.SECTION_BACK_MODE))
                .nav(I18n.t(S.main_set_input_controls), I18n.t(S.main_set_input_controls_sub),
                    PrefsStore.inputControlsSummary(this),
                    () -> openSettingsSection(SettingsSectionActivity.SECTION_INPUT_CONTROLS))
                .nav(I18n.t(S.main_set_keybindings), I18n.t(S.main_set_keybindings_sub),
                    SettingsSectionActivity.keybindingsSummary(this),
                    () -> openSettingsSection(SettingsSectionActivity.SECTION_KEYBINDINGS))
                .nav(I18n.t(S.main_set_gamepad), I18n.t(S.main_set_gamepad_sub),
                    PrefsStore.gamepadSummary(this),
                    () -> openSettingsSection(SettingsSectionActivity.SECTION_GAMEPAD))
                .nav(I18n.t(S.main_set_file_dialog), I18n.t(S.main_set_file_dialog_sub),
                    PrefsStore.fileDialogModeLabel(PrefsStore.getFileDialogMode(this)),
                    () -> openSettingsSection(SettingsSectionActivity.SECTION_FILE_DIALOG))
                .nav(I18n.t(S.main_set_ext_display), I18n.t(S.main_set_ext_display_sub),
                    extDisplaySummary(),
                    () -> openSettingsSection(SettingsSectionActivity.SECTION_EXT_DISPLAY))
                .nav(I18n.t(S.main_set_aquicast), I18n.t(S.main_set_aquicast_sub),
                    aquicastSummary(),
                    () -> openSettingsSection(SettingsSectionActivity.SECTION_AQUICAST)))
            /* 2. Instance Defaults */
            .section(I18n.t(S.main_sec_defaults), card -> card
                .nav(I18n.t(S.main_set_binds), bindSub, () -> openSettingsSection(SettingsSectionActivity.SECTION_BINDS))
                .nav(I18n.t(S.main_set_lang),
                    lang.isEmpty() ? I18n.t(S.main_set_lang_default, GuestConfigLogic.DEFAULT_LANG) : lang,
                    () -> openSettingsSection(SettingsSectionActivity.SECTION_LANG))
                .nav(I18n.t(S.main_set_network), netSub, () -> openSettingsSection(SettingsSectionActivity.SECTION_NETWORK))
                .nav(I18n.t(S.main_set_templates),
                    I18n.p(S.main_set_templates_sub_one, S.main_set_templates_sub_other, tplCount),
                    () -> startActivity(new Intent(this, TemplatesActivity.class))))
            /* 3. Mirrors, Sources & Storage */
            .section(I18n.t(S.main_sec_repos), card -> card
                .nav(I18n.t(S.main_set_mirrors), I18n.t(S.main_set_mirrors_sub, PrefsStore.mirrorLabel(this)),
                    () -> startActivity(new Intent(this, MirrorsActivity.class)))
                .nav(I18n.t(S.main_set_sources), I18n.t(S.main_set_sources_sub, StorePrefs.sourcesSummary(this)),
                    () -> startActivity(new Intent(this, SourcesActivity.class)))
                .nav(I18n.t(S.main_set_storage), storageSub,
                    () -> openSettingsSection(SettingsSectionActivity.SECTION_STORAGE))
                .nav(I18n.t(S.setsec_backup_title), I18n.t(S.setsec_backup_main_sub),
                    ConfigSyncStore.summaryForSettingsRow(this),
                    () -> openSettingsSection(SettingsSectionActivity.SECTION_BACKUP)))
            /* 4. Graphics & Drivers */
            .section(I18n.t(S.main_sec_gpu), card -> card
                .nav(I18n.t(S.main_set_guest_turnip), guestTurnipSub,
                    () -> startActivity(TurnipActivity.intent(this, false, null)))
                .nav(I18n.t(S.main_set_host_turnip), hostTurnipSub,
                    () -> startActivity(TurnipActivity.intent(this, true, null)))
                .toggle(I18n.t(S.main_set_zink), I18n.t(S.main_set_zink_sub), PrefsStore.isZinkEnabled(this), on -> {
                    PrefsStore.setZinkEnabled(this, on);
                    FlakeAssetSync.syncAllInstalledAsync(this);
                })
                .toggle(I18n.t(S.main_set_vgbm), I18n.t(S.main_set_vgbm_sub), PrefsStore.isExperimentalVgbmEnabled(this), on ->
                    PrefsStore.setExperimentalVgbmEnabled(this, on))
                .nav(I18n.t(S.main_set_vk_icd),
                    icd.isEmpty() ? I18n.t(S.main_set_vk_icd_auto, InstanceProvisioner.DEFAULT_VK_ICD_DIR) : icd,
                    () -> openSettingsSection(SettingsSectionActivity.SECTION_VK_ICD))
                .nav(I18n.t(S.main_set_hud), I18n.t(S.main_set_hud_sub),
                    PrefsStore.isHudEnabled(this)
                        ? PrefsStore.hudPositionLabel(PrefsStore.getHudPosition(this))
                        : I18n.t(S.common_disabled),
                    () -> openSettingsSection(SettingsSectionActivity.SECTION_HUD)))
            /* 5. Compatibility & Security */
            .section(I18n.t(S.main_sec_compat), card -> card
                .toggle(I18n.t(S.main_set_glycin), I18n.t(S.main_set_glycin_sub), PrefsStore.isCompatGlycin(this), on -> {
                    PrefsStore.setCompatGlycin(this, on);
                    FlakeAssetSync.syncAllInstalledAsync(this);
                })
                .toggle(I18n.t(S.main_set_sandbox), I18n.t(S.main_set_sandbox_sub), PrefsStore.isCompatSandbox(this), on -> {
                    PrefsStore.setCompatSandbox(this, on);
                    FlakeAssetSync.syncAllInstalledAsync(this);
                })
                .toggle(I18n.t(S.setsec_compat_data_control_title), I18n.t(S.setsec_compat_data_control_sub),
                    PrefsStore.isAllowDataControl(this), on -> {
                        PrefsStore.setAllowDataControl(this, on);
                        WaylandServer.setAllowDataControl(on);
                    }))
            /* 6. Service & Reliability */
            .section(I18n.t(S.main_sec_service), card -> {
                if (canOpenTasks) {
                    card.nav(I18n.t(S.main_set_conn_status), connSub, "PID " + Process.myPid(),
                        () -> RunningTasksDialog.show(this, null));
                } else {
                    card.info(I18n.t(S.main_set_conn_status), connSub,
                        UiKit.text(this, "PID " + Process.myPid(), 13.5f, p.textSecondary, UiKit.SANS_MED));
                }
                card.info(I18n.t(S.main_set_gfx_runtime), WaylandServer.gpuStatusLabel(this),
                        UiKit.text(this, "Janux", 13.5f, p.textSecondary, UiKit.SANS_MED))
                    .info(I18n.t(S.main_set_host_kernel),
                        uts.release + " · " + uts.machine + " · API " + Build.VERSION.SDK_INT,
                        UiKit.text(this, uts.sysname, 13.5f, p.textSecondary, UiKit.SANS_MED))
                    .nav(I18n.t(S.main_set_audio), I18n.t(S.main_set_audio_sub),
                        PrefsStore.audioSettingsSummary(this),
                        () -> openSettingsSection(SettingsSectionActivity.SECTION_AUDIO))
                    .action(I18n.t(S.main_set_restart_wl), I18n.t(S.main_set_restart_wl_sub), false, () -> {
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
                    })
                    .nav(I18n.t(S.main_set_all_logs), I18n.t(S.main_set_all_logs_sub), () -> {
                        Intent i = new Intent(this, LogActivity.class);
                        i.putExtra(LogActivity.EXTRA_INSTANCE_ID, "");
                        startActivity(i);
                    })
                    .nav(I18n.t(S.main_set_all_files),
                        storageGranted ? I18n.t(S.main_set_all_files_on) : I18n.t(S.main_set_all_files_off),
                        storageGranted ? I18n.t(S.common_enabled) : I18n.t(S.common_disabled),
                        this::openStoragePermissionSettings);
                if (Build.VERSION.SDK_INT >= 33) {
                    boolean notifOk = checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED;
                    card.nav(I18n.t(S.main_set_notif_perm),
                        notifOk ? I18n.t(S.main_set_notif_on) : I18n.t(S.main_set_notif_off),
                        notifOk ? I18n.t(S.main_granted) : I18n.t(S.main_not_granted),
                        () -> requestPermissions(new String[]{ Manifest.permission.POST_NOTIFICATIONS }, REQ_NOTIF));
                }
                card.nav(I18n.t(S.rel_set_battery_title),
                        battIgnored ? I18n.t(S.rel_set_battery_on) : I18n.t(S.rel_set_battery_off),
                        battIgnored ? I18n.t(S.rel_battery_unrestricted) : I18n.t(S.rel_battery_optimized),
                        this::openBatterySettings)
                    .nav(I18n.t(Build.VERSION.SDK_INT >= 31 ? S.main_set_phantom : S.rel_page_title),
                        I18n.t(Build.VERSION.SDK_INT >= 31 ? S.main_set_phantom_sub : S.rel_page_sub),
                        ReliabilityUi.phantomShortStatusLabel(this),
                        () -> openSettingsSection(SettingsSectionActivity.SECTION_RELIABILITY));
            })
            /* 7. About */
            .section(I18n.t(S.main_sec_about), card -> card
                .nav(I18n.t(S.main_set_about), I18n.t(S.main_set_about_sub),
                    "v" + appVersionName(), () -> openSettingsSection(SettingsSectionActivity.SECTION_ABOUT)));

        return col;
    }

    @Override
    public void onRequestPermissionsResult(int req, String[] perms, int[] grants) {
        super.onRequestPermissionsResult(req, perms, grants);
        if (req == REQ_NOTIF || req == REQ_STORAGE) {
            if (req == REQ_STORAGE && pendingStorageCheck) {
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
