package today.honkai.oronix;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageInfo;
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
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

public final class MainActivity extends Activity {
    private static final int REQ_NOTIF = 302;
    private static final int REQ_STORAGE = 303;
    private static final String STATE_TAB = "active_tab";

    private UiKit.Palette p;
    private int i18nVer;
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
        if (!isFinishing() && !isDestroyed() && activeTab == 0) renderCurrentTab();
    };
    private final WaylandServer.WindowListener winListener = new WaylandServer.WindowListener() {
        @Override public void onWindowOpened(int winId, String title, String appId, String instanceId) {}
        @Override public void onWindowClosed(int winId) {}
        @Override public void onWindowChanged(int winId) {
            if (!isFinishing() && !isDestroyed()) renderCurrentTab();
        }
    };
    private final ExternalDisplayController.ExternalDisplayListener extDisplayListener = () -> {
        if (!isFinishing() && !isDestroyed()) renderCurrentTab();
    };
    private boolean resumed = false;
    private String lastRenderedAudioSummary;
    private final AudioOutputController.AudioOutputListener audioOutputListener = () -> {
        if (!resumed || isFinishing() || isDestroyed() || activeTab != 1) return;
        String summary = AudioOutputController.getInstance().currentSummaryLabel(this);
        if (!summary.equals(lastRenderedAudioSummary)) {
            renderCurrentTab();
        }
    };
    private final Runnable gamepadListener = () -> {
        if (resumed && !isFinishing() && !isDestroyed() && activeTab == 1) {
            renderCurrentTab();
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (savedInstanceState != null) activeTab = Math.min(1, Math.max(0, savedInstanceState.getInt(STATE_TAB, 0)));
        p = UiKit.applyThemeAndBars(this);
        i18nVer = I18n.version();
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

        root.addView(topBar, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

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
            LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(dp(22), dp(22));
            item.addView(iv, ilp);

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
        root.addView(navWrap, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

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

    private String recommendedTurnip = "";
    private boolean gpuProbeStarted;
    private boolean pendingStorageCheck;
    private boolean pendingBatteryCheck;

    private boolean isArm64() {
        return "arm64-v8a".equals(Distro.deviceAbi());
    }

    private boolean needsTurnipGuide() {
        return isArm64() && !recommendedTurnip.isEmpty() && !Distro.isTurnipHintDismissed(this)
            && (!Distro.hostTurnipFile(this).isFile() || !Distro.sharedTurnipFile(this).isFile());
    }

    private void syncRecommendedTurnip(boolean allowAsyncProbe) {
        if (!isArm64()) { recommendedTurnip = ""; return; }
        recommendedTurnip = GpuDeviceProbe.recommendForCurrentDevice(GpuDeviceProbe.cachedGpuRenderer());
        if (!allowAsyncProbe || gpuProbeStarted || GpuDeviceProbe.isGpuProbed()
            || Distro.isTurnipHintDismissed(this)
            || (Distro.hostTurnipFile(this).isFile() && Distro.sharedTurnipFile(this).isFile())) {
            return;
        }
        gpuProbeStarted = true;
        Thread t = new Thread(() -> {
            String gpu = GpuDeviceProbe.probeGpuRenderer();
            String rec = GpuDeviceProbe.recommendForCurrentDevice(gpu);
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                if (!rec.equals(recommendedTurnip)) {
                    recommendedTurnip = rec;
                    if (activeTab == 0) renderCurrentTab();
                }
            });
        }, "OronixGpuProbe");
        t.setDaemon(true);
        t.start();
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putInt(STATE_TAB, activeTab);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (UiKit.isDark(this) != p.dark || I18n.version() != i18nVer) {
            recreate();
            return;
        }
        resumed = true;
        WaylandServer.setForeground(this, true);
        LinuxService.addStateListener(stateListener);
        WaylandServer.addWindowListener(winListener);
        ReliabilityMonitor.addIncidentListener(incidentListener);
        ExternalDisplayController.getInstance().ensureMonitoring(this);
        ExternalDisplayController.getInstance().addListener(extDisplayListener);
        AudioOutputController.getInstance().addListener(this, audioOutputListener);
        GamepadServer.addDeviceListener(gamepadListener);
        if (pendingStorageCheck) {
            pendingStorageCheck = false;
            if (Distro.hasAllFilesAccess(this)) {
                String msg = LinuxService.runningCount() > 0
                    ? I18n.t(S.main_storage_granted_restart)
                    : I18n.t(S.main_storage_granted);
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
            }
        }
        if (pendingBatteryCheck) {
            pendingBatteryCheck = false;
            if (Distro.isIgnoringBatteryOptimizations(this)) {
                Toast.makeText(this, I18n.t(S.rel_battery_granted_toast), Toast.LENGTH_SHORT).show();
            }
        }
        syncRecommendedTurnip(false);
        renderCurrentTab();
        NixGcHelper.maybePromptPendingGc(this, p, this::renderCurrentTab);
    }

    @Override
    protected void onPause() {
        resumed = false;
        WaylandServer.setForeground(this, false);
        LinuxService.removeStateListener(stateListener);
        WaylandServer.removeWindowListener(winListener);
        ReliabilityMonitor.removeIncidentListener(incidentListener);
        ExternalDisplayController.getInstance().removeListener(extDisplayListener);
        AudioOutputController.getInstance().removeListener(audioOutputListener);
        GamepadServer.removeDeviceListener(gamepadListener);
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        resumed = false;
        LinuxService.removeStateListener(stateListener);
        WaylandServer.removeWindowListener(winListener);
        ReliabilityMonitor.removeIncidentListener(incidentListener);
        ExternalDisplayController.getInstance().removeListener(extDisplayListener);
        AudioOutputController.getInstance().removeListener(audioOutputListener);
        GamepadServer.removeDeviceListener(gamepadListener);
        super.onDestroy();
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (UiKit.isDark(this) != p.dark || I18n.version() != i18nVer || UiKit.gridColumns(this) != lastCols) {
            recreate();
        } else if (activeTab == 1 && getWindow() != null) {
            getWindow().getDecorView().post(() -> {
                if (!isFinishing() && !isDestroyed() && activeTab == 1) renderCurrentTab();
            });
        }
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

        /* Status Banner matching avfbox screenshot 1 */
        FrameLayout banner = UiKit.watermarkCard(
            this, p.greenBgStart, p.greenBgEnd, 20f, R.drawable.ic_check_badge, 0, 108, 10, 14);
        LinearLayout bannerInner = new LinearLayout(this);
        bannerInner.setOrientation(LinearLayout.HORIZONTAL);
        bannerInner.setGravity(Gravity.CENTER_VERTICAL);
        bannerInner.setPadding(dp(16), dp(14), dp(64), dp(14));
        bannerInner.setMinimumHeight(dp(64));

        TurnipLogic.GpuState globalGpu = Distro.classifyGlobalGpu(this, instances);
        String gpuLabel = TurnipLogic.globalGpuBannerLabel(
            globalGpu, WaylandServer.isGpuAvailable(), WaylandServer.gpuShortLabel(this));
        String chipText = "lkernel · " + I18n.t(S.main_rootless) + " · " + gpuLabel;
        bannerInner.addView(UiKit.metaChip(this, p, chipText, R.drawable.ic_chip, true));
        int running = LinuxService.runningCount();
        int totalItems = RunningTasksDialog.activeItemCount(null);
        String bannerLabel = DesktopLogic.formatBannerRunningLabel(running, totalItems);
        if (!bannerLabel.isEmpty()) {
            bannerInner.addView(
                UiKit.clickablePill(this, bannerLabel, p.greenPill, p.greenPillText, p.greenBtnBg,
                    0, 26, 11.5f, 8f, v -> RunningTasksDialog.show(this, null)),
                UiKit.lpWrap(this, 8, 0, 0, 0));
        }
        banner.addView(bannerInner, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER_VERTICAL));
        banner.setClickable(true);
        banner.setOnClickListener(v -> selectTab(1));
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.topMargin = dp(4);
        col.addView(banner, blp);

        maybeAddExternalDisplayBanner(col);
        ReliabilityUi.maybeAddIncidentCard(this, p, col, this::renderCurrentTab);
        boolean hasStorageGuide = maybeAddStorageGuide(col);
        boolean hasTurnipGuide = maybeAddTurnipGuide(col, instances.isEmpty());
        ReliabilityUi.maybeAddBatteryGuide(this, p, col, instances.size(), running,
            hasStorageGuide, hasTurnipGuide, this::openBatterySettings, this::renderCurrentTab);
        col.addView(UiKit.sectionHeader(this, p, instances.isEmpty()
            ? I18n.t(S.main_instances_header) : I18n.t(S.main_instances_header_count, instances.size())));

        if (instances.isEmpty()) {
            LinearLayout empty = new LinearLayout(this);
            empty.setOrientation(LinearLayout.VERTICAL);
            empty.setGravity(Gravity.CENTER_HORIZONTAL);
            empty.setBackground(UiKit.roundRect(this, p.surface, 20f));
            empty.setPadding(dp(24), dp(36), dp(24), dp(32));

            ImageView iv = new ImageView(this);
            iv.setImageResource(R.drawable.ic_box);
            iv.setImageTintList(ColorStateList.valueOf(p.textTertiary));
            empty.addView(iv, new LinearLayout.LayoutParams(dp(40), dp(40)));

            TextView et = UiKit.text(this, I18n.t(S.main_empty_title), 16f, p.textPrimary, UiKit.SANS_BOLD);
            et.setGravity(Gravity.CENTER);
            et.setPadding(0, dp(12), 0, dp(4));
            empty.addView(et);

            TextView es = UiKit.text(this, I18n.t(S.main_empty_sub),
                13f, p.textSecondary, UiKit.SANS);
            es.setGravity(Gravity.CENTER);
            es.setPadding(0, 0, 0, dp(18));
            empty.addView(es);

            LinearLayout add = UiKit.tonalButton(this, I18n.t(S.main_create_instance), R.drawable.ic_add, p.accentSoft, p.accentText, p.accentPressed);
            add.setOnClickListener(v -> openCreateInstance());
            empty.addView(add);

            col.addView(empty, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            return col;
        }

        List<View> cards = new ArrayList<>();
        for (Instance inst : instances) cards.add(buildInstanceCard(inst));
        UiKit.addToGrid(this, col, cards, UiKit.gridColumns(this), 12);
        return col;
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

        FrameLayout badge = UiKit.nixBadge(this, p, 48);
        top.addView(badge, new LinearLayout.LayoutParams(dp(48), dp(48)));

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
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.topMargin = dp(14);

        LinearLayout chips = new LinearLayout(this);
        chips.setOrientation(LinearLayout.HORIZONTAL);
        chips.setGravity(Gravity.CENTER_VERTICAL);
        TurnipLogic.GpuState gpuState = Distro.classifyInstanceGpu(this, inst);
        chips.addView(UiKit.metaChip(this, p,
            TurnipLogic.gpuBadgeLabel(gpuState),
            R.drawable.ic_gpu, false));
        if (running) {
            int active = RunningTasksDialog.activeItemCount(inst.id);
            if (active > 0) {
                chips.addView(UiKit.clickableMetaChip(this, p,
                    DesktopLogic.formatInstanceChipLabel(active, false), R.drawable.ic_apps, false,
                    v -> RunningTasksDialog.show(this, inst.id)),
                    UiKit.lpWrap(this, 6, 0, 0, 0));
            } else {
                chips.addView(UiKit.metaChip(this, p, I18n.t(S.common_ready), R.drawable.ic_apps, false),
                    UiKit.lpWrap(this, 6, 0, 0, 0));
            }
        } else if (inst.cachedAppCount > 0) {
            chips.addView(UiKit.metaChip(this, p,
                I18n.p(S.main_app_count_one, S.main_app_count_other, inst.cachedAppCount), R.drawable.ic_apps, false),
                UiKit.lpWrap(this, 6, 0, 0, 0));
        } else {
            chips.addView(UiKit.metaChip(this, p, Distro.deviceAbi(), R.drawable.ic_chip, false),
                UiKit.lpWrap(this, 6, 0, 0, 0));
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
        card.addView(bottom, blp);
        return card;
    }

    private void maybeAddExternalDisplayBanner(LinearLayout col) {
        ExternalDisplayController edc = ExternalDisplayController.getInstance();
        boolean projecting = ExternalDisplayController.isProjecting();
        boolean connected = edc.hasAvailableDisplay();
        if (!projecting && !connected) return;

        String dispLabel = edc.connectedDisplayLabel();
        if (dispLabel == null || dispLabel.isEmpty()) dispLabel = I18n.t(S.ext_display_generic);

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(UiKit.roundRect(this, p.surface, 20f));
        card.setPadding(dp(16), dp(14), dp(16), dp(14));

        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        ImageView icon = new ImageView(this);
        icon.setImageResource(R.drawable.ic_display);
        icon.setImageTintList(ColorStateList.valueOf(projecting ? p.greenPillText : p.accentText));
        LinearLayout.LayoutParams icLp = new LinearLayout.LayoutParams(dp(18), dp(18));
        icLp.setMarginEnd(dp(8));
        head.addView(icon, icLp);
        TextView title = UiKit.text(this, I18n.t(S.ext_banner_title), 15f, p.textPrimary, UiKit.SANS_BOLD);
        head.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        head.addView(UiKit.pill(this,
            I18n.t(projecting ? S.ext_status_projecting : S.ext_status_connected),
            projecting ? p.greenPill : p.accentSoft,
            projecting ? p.greenPillText : p.accentText,
            0, 22, 11f, 999f));
        card.addView(head);

        String subTxt = projecting
            ? I18n.t(S.ext_banner_projecting_sub, dispLabel)
            : I18n.t(S.ext_banner_idle_sub, dispLabel);
        TextView sub = UiKit.text(this, subTxt, 12.5f, p.textSecondary, UiKit.SANS);
        sub.setPadding(0, dp(6), 0, dp(12));
        card.addView(sub);

        LinearLayout btns = new LinearLayout(this);
        btns.setOrientation(LinearLayout.HORIZONTAL);
        btns.setGravity(Gravity.CENTER_VERTICAL);
        if (projecting) {
            LinearLayout openPad = UiKit.tonalButton(this, I18n.t(S.ext_btn_open_touchpad),
                R.drawable.ic_display, p.accentSoft, p.accentText, p.accentPressed);
            openPad.setOnClickListener(v -> {
                Intent i = new Intent(this, TouchpadControllerActivity.class);
                i.addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                startActivity(i);
            });
            btns.addView(openPad);
            LinearLayout stop = UiKit.tonalButton(this, I18n.t(S.ext_btn_return_phone),
                0, p.surfaceMuted, p.textPrimary, p.surfacePressed);
            stop.setOnClickListener(v -> edc.stopProjection(true));
            btns.addView(stop, UiKit.lpWrap(this, 8, 0, 0, 0));
        } else {
            LinearLayout start = UiKit.tonalButton(this, I18n.t(S.ext_btn_project),
                R.drawable.ic_display, p.accentSoft, p.accentText, p.accentPressed);
            start.setOnClickListener(v -> edc.startProjection(this, 0, 0));
            btns.addView(start);
            LinearLayout cfg = UiKit.tonalButton(this, I18n.t(S.main_tab_settings),
                0, p.surfaceMuted, p.textSecondary, p.surfacePressed);
            cfg.setOnClickListener(v -> startActivity(
                SettingsSectionActivity.intent(this, SettingsSectionActivity.SECTION_EXT_DISPLAY)));
            btns.addView(cfg, UiKit.lpWrap(this, 8, 0, 0, 0));
        }
        card.addView(btns);

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(12);
        col.addView(card, lp);
    }

    private String extDisplaySummary() {
        if (ExternalDisplayController.isProjecting()) return I18n.t(S.ext_status_projecting);
        if (ExternalDisplayController.getInstance().hasAvailableDisplay()) return I18n.t(S.ext_status_connected);
        return SettingsSectionActivity.extResolutionShortLabel(Distro.getExtResolution(this));
    }

    private boolean maybeAddStorageGuide(LinearLayout col) {
        if (Distro.hasAllFilesAccess(this) || Distro.isStorageHintDismissed(this)
            || !Distro.usesExternalStorageBinds(this, null)) {
            return false;
        }
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(UiKit.roundRect(this, p.surface, 20f));
        card.setPadding(dp(16), dp(14), dp(16), dp(14));

        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = UiKit.text(this, I18n.t(S.main_storage_guide_title), 15f, p.textPrimary, UiKit.SANS_BOLD);
        head.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        head.addView(UiKit.pill(this, I18n.t(S.main_not_granted), p.accentSoft, p.accentText, 0, 22, 11f, 999f));
        card.addView(head);

        String msg = I18n.t(S.main_storage_guide_msg);
        TextView sub = UiKit.text(this, msg, 12.5f, p.textSecondary, UiKit.SANS);
        sub.setPadding(0, dp(6), 0, dp(12));
        card.addView(sub);

        LinearLayout btns = new LinearLayout(this);
        btns.setOrientation(LinearLayout.HORIZONTAL);
        btns.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout go = UiKit.tonalButton(this, I18n.t(S.main_go_enable),
            R.drawable.ic_shield, p.accentSoft, p.accentText, p.accentPressed);
        go.setOnClickListener(v -> openStoragePermissionSettings());
        btns.addView(go);
        LinearLayout skip = UiKit.tonalButton(this, I18n.t(S.main_not_now), 0, p.surfaceMuted, p.textSecondary, p.surfacePressed);
        skip.setOnClickListener(v -> {
            Distro.setStorageHintDismissed(this, true);
            renderCurrentTab();
        });
        btns.addView(skip, UiKit.lpWrap(this, 8, 0, 0, 0));
        card.addView(btns);

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(12);
        col.addView(card, lp);
        return true;
    }

    private void openStoragePermissionSettings() {
        pendingStorageCheck = !Distro.hasAllFilesAccess(this);
        Distro.openAllFilesAccessSettings(this, REQ_STORAGE);
    }

    private void openBatterySettings() {
        pendingBatteryCheck = !Distro.isIgnoringBatteryOptimizations(this);
        Distro.openBatteryOptimizationSettings(this);
    }

    private boolean maybeAddTurnipGuide(LinearLayout col, boolean noInstances) {
        if (!needsTurnipGuide()) return false;
        boolean hasHost = Distro.hostTurnipFile(this).isFile();
        boolean hasGuest = Distro.sharedTurnipFile(this).isFile();
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(UiKit.roundRect(this, p.surface, 20f));
        card.setPadding(dp(16), dp(14), dp(16), dp(14));

        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = UiKit.text(this, I18n.t(S.main_turnip_guide_title), 15f, p.textPrimary, UiKit.SANS_BOLD);
        head.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        head.addView(UiKit.pill(this, I18n.t(S.main_recommended_badge, recommendedTurnip), p.accentSoft, p.accentText, 0, 22, 11f, 999f));
        card.addView(head);

        String msg = I18n.t(S.main_turnip_guide_status,
                hasHost ? I18n.t(S.main_installed) : I18n.t(S.main_not_installed),
                hasGuest ? I18n.t(S.main_installed) : I18n.t(S.main_not_installed)) + "\n"
            + (noInstances && !hasGuest
                ? I18n.t(S.main_turnip_guide_before_create)
                : I18n.t(S.main_turnip_guide_after_create));
        TextView sub = UiKit.text(this, msg, 12.5f, p.textSecondary, UiKit.SANS);
        sub.setPadding(0, dp(6), 0, dp(12));
        card.addView(sub);

        LinearLayout btns = new LinearLayout(this);
        btns.setOrientation(LinearLayout.HORIZONTAL);
        btns.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout go = UiKit.tonalButton(this, I18n.t(S.main_turnip_dual_setup_btn),
            R.drawable.ic_download, p.accentSoft, p.accentText, p.accentPressed);
        go.setOnClickListener(v -> startActivity(TurnipActivity.dualSetupIntent(this)));
        btns.addView(go);
        LinearLayout skip = UiKit.tonalButton(this, I18n.t(S.main_not_now), 0, p.surfaceMuted, p.textSecondary, p.surfacePressed);
        skip.setOnClickListener(v -> {
            Distro.setTurnipHintDismissed(this, true);
            renderCurrentTab();
        });
        btns.addView(skip, UiKit.lpWrap(this, 8, 0, 0, 0));
        card.addView(btns);

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(12);
        col.addView(card, lp);
        return true;
    }

    private void openInstanceDetail(String instId) {
        Intent i = new Intent(this, InstanceDetailActivity.class);
        i.putExtra(InstanceDetailActivity.EXTRA_INSTANCE_ID, instId);
        startActivity(i);
    }

    private void openCreateInstance() {
        if (!Distro.isSupportedAbi()) {
            Toast.makeText(this, I18n.t(S.distro_err_unsupported_abi, Distro.deviceAbi()), Toast.LENGTH_LONG).show();
            return;
        }
        startActivity(new Intent(this, CreateInstanceActivity.class));
    }

    /* ======================== TAB 1: SETTINGS ======================== */

    private View buildSettingsTab() {
        LinearLayout col = UiKit.centeredColumn(this, false);

        /* 1. Appearance & Window */
        TextView firstHdr = UiKit.sectionHeader(this, p, I18n.t(S.main_sec_appearance));
        ((LinearLayout.LayoutParams) firstHdr.getLayoutParams()).topMargin = dp(4);
        col.addView(firstHdr);

        LinearLayout appCard = UiKit.groupedCard(this, p);
        String[] themeKeys = { Distro.THEME_SYSTEM, Distro.THEME_LIGHT, Distro.THEME_DARK };
        String[] themeLabels = { I18n.t(S.common_follow_system), I18n.t(S.distro_theme_light), I18n.t(S.distro_theme_dark) };
        String curTheme = Distro.getTheme(this);
        int themeSel = 0;
        for (int i = 0; i < themeKeys.length; i++) if (themeKeys[i].equals(curTheme)) themeSel = i;
        appCard.addView(UiKit.segmentedRow(this, p, I18n.t(S.main_set_theme), themeLabels, themeSel, idx -> {
            Distro.setTheme(this, themeKeys[idx]);
            PortalBridge.notifyThemeChanged(this, null);
            recreate();
        }));
        appCard.addView(UiKit.hairline(this, p, 18));
        appCard.addView(UiKit.settingsRow(this, p, I18n.t(S.main_set_app_lang),
            I18n.t(S.main_set_app_lang_sub),
            valueChevron(Distro.appLangLabel(this)),
            v -> startActivity(SettingsSectionActivity.intent(this, SettingsSectionActivity.SECTION_APP_LANG))));
        appCard.addView(UiKit.hairline(this, p, 18));
        appCard.addView(UiKit.settingsRow(this, p, I18n.t(S.main_set_status_bar),
            I18n.t(S.main_set_status_bar_sub),
            valueChevron(Distro.statusBarModeLabel(Distro.getStatusBarMode(this))),
            v -> startActivity(SettingsSectionActivity.intent(this, SettingsSectionActivity.SECTION_STATUS_BAR))));
        appCard.addView(UiKit.hairline(this, p, 18));
        String cutHint = UiKit.detectCutoutHint(this);
        String cutSub = cutHint.isEmpty()
            ? I18n.t(S.main_set_cutout_sub)
            : I18n.t(S.main_set_cutout_sub_cur, cutHint);
        appCard.addView(UiKit.settingsRow(this, p, I18n.t(S.main_set_cutout), cutSub,
            valueChevron(Distro.cutoutMaxDpLabel(Distro.getCutoutMaxDp(this))),
            v -> startActivity(SettingsSectionActivity.intent(this, SettingsSectionActivity.SECTION_CUTOUT))));
        appCard.addView(UiKit.hairline(this, p, 18));
        appCard.addView(UiKit.settingsRow(this, p, I18n.t(S.main_set_ime_mode),
            I18n.t(S.main_set_ime_mode_sub),
            valueChevron(Distro.imeModeLabel(Distro.getImeMode(this))),
            v -> startActivity(SettingsSectionActivity.intent(this, SettingsSectionActivity.SECTION_IME_MODE))));
        appCard.addView(UiKit.hairline(this, p, 18));
        appCard.addView(UiKit.settingsRow(this, p, I18n.t(S.main_set_back_mode),
            I18n.t(S.main_set_back_mode_sub),
            valueChevron(Distro.backModeLabel(Distro.getBackMode(this))),
            v -> startActivity(SettingsSectionActivity.intent(this, SettingsSectionActivity.SECTION_BACK_MODE))));
        appCard.addView(UiKit.hairline(this, p, 18));
        appCard.addView(UiKit.settingsRow(this, p, I18n.t(S.main_set_input_controls),
            I18n.t(S.main_set_input_controls_sub),
            valueChevron(Distro.inputControlsSummary(this)),
            v -> startActivity(SettingsSectionActivity.intent(this, SettingsSectionActivity.SECTION_INPUT_CONTROLS))));
        appCard.addView(UiKit.hairline(this, p, 18));
        appCard.addView(UiKit.settingsRow(this, p, I18n.t(S.main_set_gamepad),
            I18n.t(S.main_set_gamepad_sub),
            valueChevron(Distro.gamepadSummary(this)),
            v -> startActivity(SettingsSectionActivity.intent(this, SettingsSectionActivity.SECTION_GAMEPAD))));
        appCard.addView(UiKit.hairline(this, p, 18));
        appCard.addView(UiKit.settingsRow(this, p, I18n.t(S.main_set_ext_display),
            I18n.t(S.main_set_ext_display_sub),
            valueChevron(extDisplaySummary()),
            v -> startActivity(SettingsSectionActivity.intent(this, SettingsSectionActivity.SECTION_EXT_DISPLAY))));
        appCard.addView(UiKit.hairline(this, p, 18));
        String audioSummary = AudioOutputController.getInstance().currentSummaryLabel(this);
        lastRenderedAudioSummary = audioSummary;
        appCard.addView(UiKit.settingsRow(this, p, I18n.t(S.main_set_audio_output),
            I18n.t(S.main_set_audio_output_sub),
            valueChevron(audioSummary),
            v -> startActivity(SettingsSectionActivity.intent(this, SettingsSectionActivity.SECTION_AUDIO_OUTPUT))));
        col.addView(appCard, UiKit.lpMatchWrap(this, 0, 0));

        /* 2. Instance Defaults */
        col.addView(UiKit.sectionHeader(this, p, I18n.t(S.main_sec_defaults)));
        LinearLayout defCard = UiKit.groupedCard(this, p);
        String[] defBinds = Distro.parseBinds(Distro.getBindsRaw(this));
        int bindCount = defBinds.length;
        boolean storageGranted = Distro.hasAllFilesAccess(this);
        boolean defUsesExt = DesktopLogic.usesExternalStorageBind(
            defBinds, Environment.getExternalStorageDirectory().getAbsolutePath());
        String bindSub = bindCount == 0 ? I18n.t(S.common_none)
            : (defUsesExt && !storageGranted
                ? I18n.t(S.main_set_binds_need_perm, bindCount)
                : I18n.t(S.main_set_binds_count, bindCount));
        defCard.addView(UiKit.settingsRow(this, p, I18n.t(S.main_set_binds), bindSub, UiKit.chevron(this, p),
            v -> startActivity(SettingsSectionActivity.intent(this, SettingsSectionActivity.SECTION_BINDS))));
        defCard.addView(UiKit.hairline(this, p, 18));

        String lang = Distro.getLang(this);
        defCard.addView(UiKit.settingsRow(this, p, I18n.t(S.main_set_lang),
            lang.isEmpty() ? I18n.t(S.main_set_lang_default, DesktopLogic.DEFAULT_LANG) : lang,
            UiKit.chevron(this, p),
            v -> startActivity(SettingsSectionActivity.intent(this, SettingsSectionActivity.SECTION_LANG))));
        defCard.addView(UiKit.hairline(this, p, 18));

        String proxy = Distro.getProxy(this);
        String netSub = I18n.t(S.main_set_network_sub,
            proxy.isEmpty() ? I18n.t(S.common_follow_system) : proxy,
            Distro.githubMirrorSummaryLabel(this, proxy));
        defCard.addView(UiKit.settingsRow(this, p, I18n.t(S.main_set_network), netSub, UiKit.chevron(this, p),
            v -> startActivity(SettingsSectionActivity.intent(this, SettingsSectionActivity.SECTION_NETWORK))));

        defCard.addView(UiKit.hairline(this, p, 18));
        int tplCount = TemplateStore.listAll(this).size();
        defCard.addView(UiKit.settingsRow(this, p, I18n.t(S.main_set_templates),
            I18n.p(S.main_set_templates_sub_one, S.main_set_templates_sub_other, tplCount),
            UiKit.chevron(this, p), v -> startActivity(new Intent(this, TemplatesActivity.class))));
        defCard.addView(UiKit.hairline(this, p, 18));
        int sshKeyCount = SshKeyStore.list(this).size();
        String sshSub = sshKeyCount == 0
            ? I18n.t(S.main_set_ssh_keys_empty)
            : I18n.p(S.main_set_ssh_keys_one, S.main_set_ssh_keys_other, sshKeyCount);
        defCard.addView(UiKit.settingsRow(this, p, I18n.t(S.main_set_ssh_keys), sshSub, UiKit.chevron(this, p),
            v -> startActivity(new Intent(this, SshKeysActivity.class))));
        col.addView(defCard, UiKit.lpMatchWrap(this, 0, 0));

        /* 3. Mirrors, Sources & Storage */
        col.addView(UiKit.sectionHeader(this, p, I18n.t(S.main_sec_repos)));
        LinearLayout repoCard = UiKit.groupedCard(this, p);
        repoCard.addView(UiKit.settingsRow(this, p, I18n.t(S.main_set_mirrors),
            I18n.t(S.main_set_mirrors_sub, Distro.mirrorLabel(this)),
            UiKit.chevron(this, p), v -> startActivity(new Intent(this, MirrorsActivity.class))));
        repoCard.addView(UiKit.hairline(this, p, 18));
        repoCard.addView(UiKit.settingsRow(this, p, I18n.t(S.main_set_sources),
            I18n.t(S.main_set_sources_sub, Distro.sourcesSummary(this)),
            UiKit.chevron(this, p), v -> startActivity(new Intent(this, SourcesActivity.class))));
        repoCard.addView(UiKit.hairline(this, p, 18));
        boolean bsCached = Distro.isBootstrapCached(this);
        long nixBytes = SettingsSectionActivity.lastSharedNixSizeBytes;
        String storageSub = (bsCached
            ? I18n.t(S.main_storage_bs_cached, InstanceStore.formatBytes(Distro.cachedBootstrapTar(this).length()))
            : I18n.t(S.main_storage_bs_uncached))
            + " · "
            + (nixBytes >= 0 ? I18n.t(S.main_storage_nix_size, InstanceStore.formatBytes(nixBytes)) : I18n.t(S.main_storage_nix_gc));
        repoCard.addView(UiKit.settingsRow(this, p, I18n.t(S.main_set_storage), storageSub, UiKit.chevron(this, p),
            v -> startActivity(SettingsSectionActivity.intent(this, SettingsSectionActivity.SECTION_STORAGE))));
        col.addView(repoCard, UiKit.lpMatchWrap(this, 0, 0));

        /* 4. Graphics & Drivers */
        col.addView(UiKit.sectionHeader(this, p, I18n.t(S.main_sec_gpu)));
        LinearLayout gpuCard = UiKit.groupedCard(this, p);
        String turnipInfo = Distro.turnipSummaryWithMeta(this, Distro.sharedTurnipFile(this),
            Distro.turnipSlot(false, null));
        gpuCard.addView(UiKit.settingsRow(this, p, I18n.t(S.main_set_guest_turnip),
            turnipInfo.isEmpty() ? I18n.t(S.main_set_guest_turnip_empty) : I18n.t(S.main_set_turnip_installed, turnipInfo),
            UiKit.chevron(this, p), v -> startActivity(TurnipActivity.intent(this, false, null))));
        gpuCard.addView(UiKit.hairline(this, p, 18));
        String hostTurnipInfo = Distro.turnipSummaryWithMeta(this, Distro.hostTurnipFile(this),
            Distro.turnipSlot(true, null));
        String hostTurnipErr = Distro.hostTurnipBlockedError(this);
        String hostTurnipSub;
        if (!hostTurnipErr.isEmpty()) {
            hostTurnipSub = I18n.t(S.main_set_turnip_tripped, hostTurnipErr);
        } else if (!hostTurnipInfo.isEmpty()) {
            hostTurnipSub = I18n.t(S.main_set_turnip_installed, hostTurnipInfo);
        } else {
            hostTurnipSub = I18n.t(S.main_set_host_turnip_empty);
        }
        gpuCard.addView(UiKit.settingsRow(this, p, I18n.t(S.main_set_host_turnip),
            hostTurnipSub, UiKit.chevron(this, p), v -> startActivity(TurnipActivity.intent(this, true, null))));
        gpuCard.addView(UiKit.hairline(this, p, 18));
        Switch zinkSw = new Switch(this);
        zinkSw.setChecked(Distro.isZinkEnabled(this));
        zinkSw.setOnCheckedChangeListener((b, on) -> {
            Distro.setZinkEnabled(this, on);
            Distro.syncAllInstalled(this);
        });
        gpuCard.addView(UiKit.settingsRow(this, p, I18n.t(S.main_set_zink),
            I18n.t(S.main_set_zink_sub),
            zinkSw, v -> zinkSw.toggle()));
        gpuCard.addView(UiKit.hairline(this, p, 18));
        String icd = Distro.getVkIcd(this);
        gpuCard.addView(UiKit.settingsRow(this, p, I18n.t(S.main_set_vk_icd),
            icd.isEmpty() ? I18n.t(S.main_set_vk_icd_auto, Distro.DEFAULT_VK_ICD) : icd,
            UiKit.chevron(this, p),
            v -> startActivity(SettingsSectionActivity.intent(this, SettingsSectionActivity.SECTION_VK_ICD))));
        gpuCard.addView(UiKit.hairline(this, p, 18));
        gpuCard.addView(UiKit.settingsRow(this, p, I18n.t(S.main_set_hud),
            I18n.t(S.main_set_hud_sub),
            valueChevron(Distro.isHudEnabled(this)
                ? Distro.hudPositionLabel(Distro.getHudPosition(this))
                : I18n.t(S.common_disabled)),
            v -> startActivity(SettingsSectionActivity.intent(this, SettingsSectionActivity.SECTION_HUD))));
        col.addView(gpuCard, UiKit.lpMatchWrap(this, 0, 0));

        /* 5. Compatibility & Security */
        col.addView(UiKit.sectionHeader(this, p, I18n.t(S.main_sec_compat)));
        LinearLayout compatCard = UiKit.groupedCard(this, p);
        Switch glycinSw = new Switch(this);
        glycinSw.setChecked(Distro.isCompatGlycin(this));
        glycinSw.setOnCheckedChangeListener((b, on) -> {
            Distro.setCompatGlycin(this, on);
            Distro.syncAllInstalled(this);
        });
        compatCard.addView(UiKit.settingsRow(this, p, I18n.t(S.main_set_glycin),
            I18n.t(S.main_set_glycin_sub),
            glycinSw, v -> glycinSw.toggle()));
        compatCard.addView(UiKit.hairline(this, p, 18));
        Switch sbSw = new Switch(this);
        sbSw.setChecked(Distro.isCompatSandbox(this));
        sbSw.setOnCheckedChangeListener((b, on) -> {
            Distro.setCompatSandbox(this, on);
            Distro.syncAllInstalled(this);
        });
        compatCard.addView(UiKit.settingsRow(this, p, I18n.t(S.main_set_sandbox),
            I18n.t(S.main_set_sandbox_sub),
            sbSw, v -> sbSw.toggle()));
        col.addView(compatCard, UiKit.lpMatchWrap(this, 0, 0));

        /* 6. Service & About */
        col.addView(UiKit.sectionHeader(this, p, I18n.t(S.main_sec_service)));
        LinearLayout svcCard = UiKit.groupedCard(this, p);
        int runCnt = LinuxService.runningCount();
        RunningTasksDialog.Snapshot snap = RunningTasksDialog.collectSnapshot(null);
        boolean canOpenTasks = runCnt > 0 || snap.totalCount() > 0;
        String connSub = DesktopLogic.formatConnectionStatusSubtitle(
            runCnt, snap.windows.size(), snap.terminalCount(), snap.backgroundApps.size());
        View connTrail = canOpenTasks
            ? valueChevron("PID " + Process.myPid())
            : UiKit.text(this, "PID " + Process.myPid(), 13.5f, p.textSecondary, UiKit.SANS_MED);
        svcCard.addView(UiKit.settingsRow(this, p, I18n.t(S.main_set_conn_status), connSub, connTrail,
            canOpenTasks ? v -> RunningTasksDialog.show(this, null) : null));
        svcCard.addView(UiKit.hairline(this, p, 18));
        svcCard.addView(UiKit.settingsRow(this, p, I18n.t(S.main_set_gfx_runtime),
            WaylandServer.gpuStatusLabel(this),
            UiKit.text(this, "lkernel", 13.5f, p.textSecondary, UiKit.SANS_MED),
            null));
        svcCard.addView(UiKit.hairline(this, p, 18));
        StructUtsname uts = Os.uname();
        svcCard.addView(UiKit.settingsRow(this, p, I18n.t(S.main_set_host_kernel),
            uts.release + " · " + uts.machine + " · API " + Build.VERSION.SDK_INT,
            UiKit.text(this, uts.sysname, 13.5f, p.textSecondary, UiKit.SANS_MED),
            null));
        svcCard.addView(UiKit.hairline(this, p, 18));
        svcCard.addView(UiKit.settingsRow(this, p, I18n.t(S.main_set_restart_wl),
            I18n.t(S.main_set_restart_wl_sub),
            null, v -> {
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
            }));
        svcCard.addView(UiKit.hairline(this, p, 18));
        svcCard.addView(UiKit.settingsRow(this, p, I18n.t(S.main_set_all_logs),
            I18n.t(S.main_set_all_logs_sub),
            UiKit.chevron(this, p), v -> {
                Intent i = new Intent(this, LogActivity.class);
                i.putExtra(LogActivity.EXTRA_INSTANCE_ID, "");
                startActivity(i);
            }));
        svcCard.addView(UiKit.hairline(this, p, 18));
        svcCard.addView(UiKit.settingsRow(this, p, I18n.t(S.main_set_all_files),
            storageGranted ? I18n.t(S.main_set_all_files_on) : I18n.t(S.main_set_all_files_off),
            valueChevron(storageGranted ? I18n.t(S.common_enabled) : I18n.t(S.common_disabled)),
            v -> openStoragePermissionSettings()));
        if (Build.VERSION.SDK_INT >= 33) {
            svcCard.addView(UiKit.hairline(this, p, 18));
            boolean notifOk = checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED;
            svcCard.addView(UiKit.settingsRow(this, p, I18n.t(S.main_set_notif_perm),
                notifOk ? I18n.t(S.main_set_notif_on) : I18n.t(S.main_set_notif_off),
                valueChevron(notifOk ? I18n.t(S.main_granted) : I18n.t(S.main_not_granted)),
                v -> requestPermissions(new String[]{ Manifest.permission.POST_NOTIFICATIONS }, REQ_NOTIF)));
        }
        svcCard.addView(UiKit.hairline(this, p, 18));
        boolean battIgnored = Distro.isIgnoringBatteryOptimizations(this);
        svcCard.addView(UiKit.settingsRow(this, p, I18n.t(S.rel_set_battery_title),
            battIgnored ? I18n.t(S.rel_set_battery_on) : I18n.t(S.rel_set_battery_off),
            valueChevron(battIgnored ? I18n.t(S.rel_battery_unrestricted) : I18n.t(S.rel_battery_optimized)),
            v -> openBatterySettings()));
        svcCard.addView(UiKit.hairline(this, p, 18));
        svcCard.addView(UiKit.settingsRow(this, p,
            I18n.t(Build.VERSION.SDK_INT >= 31 ? S.main_set_phantom : S.rel_page_title),
            I18n.t(Build.VERSION.SDK_INT >= 31 ? S.main_set_phantom_sub : S.rel_page_sub),
            valueChevron(ReliabilityUi.phantomShortStatusLabel(this)),
            v -> startActivity(SettingsSectionActivity.intent(this, SettingsSectionActivity.SECTION_RELIABILITY))));
        col.addView(svcCard, UiKit.lpMatchWrap(this, 0, 0));

        /* 7. About */
        col.addView(UiKit.sectionHeader(this, p, I18n.t(S.main_sec_about)));
        LinearLayout aboutCard = UiKit.groupedCard(this, p);
        aboutCard.addView(UiKit.settingsRow(this, p, I18n.t(S.main_set_about),
            I18n.t(S.main_set_about_sub),
            valueChevron("v" + appVersionName()),
            v -> startActivity(SettingsSectionActivity.intent(this, SettingsSectionActivity.SECTION_ABOUT))));
        col.addView(aboutCard, UiKit.lpMatchWrap(this, 0, 0));

        return col;
    }

    private LinearLayout valueChevron(String text) {
        LinearLayout trail = new LinearLayout(this);
        trail.setGravity(Gravity.CENTER_VERTICAL);
        trail.addView(UiKit.text(this, text, 14f, p.textSecondary, UiKit.SANS));
        trail.addView(UiKit.chevron(this, p), UiKit.lpWrap(this, 4, 0, 0, 0));
        return trail;
    }

    @Override
    public void onRequestPermissionsResult(int req, String[] perms, int[] grants) {
        super.onRequestPermissionsResult(req, perms, grants);
        if (req == REQ_NOTIF || req == REQ_STORAGE) {
            if (req == REQ_STORAGE && pendingStorageCheck) {
                pendingStorageCheck = false;
                if (Distro.hasAllFilesAccess(this)) {
                    Toast.makeText(this, I18n.t(S.main_storage_granted_legacy), Toast.LENGTH_SHORT).show();
                } else {
                    Toast.makeText(this, I18n.t(S.main_storage_denied_legacy), Toast.LENGTH_LONG).show();
                }
            }
            renderCurrentTab();
        }
    }

    private int dp(float v) { return UiKit.dp(this, v); }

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
}
