package today.honkai.oronix;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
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
import android.provider.Settings;
import android.system.Os;
import android.system.StructUtsname;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;
import java.util.ArrayList;
import java.util.List;

public final class MainActivity extends Activity {
    private static final int REQ_NOTIF = 302;
    private static final int REQ_STORAGE = 303;
    private static final String STATE_TAB = "active_tab";

    private UiKit.Palette p;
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
    private final WaylandServer.WindowListener winListener = new WaylandServer.WindowListener() {
        @Override public void onWindowOpened(int winId, String title, String appId, String instanceId) {}
        @Override public void onWindowClosed(int winId) {}
        @Override public void onWindowChanged(int winId) {
            if (!isFinishing() && !isDestroyed()) renderCurrentTab();
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (savedInstanceState != null) activeTab = Math.min(1, Math.max(0, savedInstanceState.getInt(STATE_TAB, 0)));
        p = UiKit.applyThemeAndBars(this);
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

        topAddBtn = UiKit.iconButton(this, p, R.drawable.ic_add, p.textPrimary, "新建");
        FrameLayout.LayoutParams alp = new FrameLayout.LayoutParams(dp(40), dp(40), Gravity.END | Gravity.CENTER_VERTICAL);
        alp.setMarginEnd(dp(10));
        topAddBtn.setOnClickListener(v -> showCreateInstanceDialog());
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
        String[] labels = { "主页", "设置" };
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
    }

    private String recommendedTurnip = "";
    private boolean gpuProbeStarted;
    private boolean pendingStorageCheck;

    private boolean isArm64() {
        return "arm64-v8a".equals(Distro.deviceAbi());
    }

    private boolean needsTurnipGuide() {
        return isArm64() && !recommendedTurnip.isEmpty() && !Distro.isTurnipHintDismissed(this)
            && (!Distro.hostTurnipFile(this).isFile() || !Distro.sharedTurnipFile(this).isFile());
    }

    private void syncRecommendedTurnip(boolean allowAsyncProbe) {
        if (!isArm64()) { recommendedTurnip = ""; return; }
        recommendedTurnip = MirrorLogic.recommendTurnipVariant(
            TurnipActivity.cachedGpuRenderer(), TurnipActivity.deviceSocModel());
        if (!allowAsyncProbe || gpuProbeStarted || TurnipActivity.isGpuProbed()
            || Distro.isTurnipHintDismissed(this)
            || (Distro.hostTurnipFile(this).isFile() && Distro.sharedTurnipFile(this).isFile())) {
            return;
        }
        gpuProbeStarted = true;
        Thread t = new Thread(() -> {
            String gpu = TurnipActivity.probeGpuRenderer();
            String rec = MirrorLogic.recommendTurnipVariant(gpu, TurnipActivity.deviceSocModel());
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
        if (UiKit.isDark(this) != p.dark) {
            recreate();
            return;
        }
        WaylandServer.setForeground(this, true);
        LinuxService.addStateListener(stateListener);
        WaylandServer.addWindowListener(winListener);
        if (pendingStorageCheck) {
            pendingStorageCheck = false;
            if (Distro.hasAllFilesAccess(this)) {
                String msg = LinuxService.runningCount() > 0
                    ? "已开启全部文件访问权限；若运行中实例仍看不到 /mnt/sdcard 文件，请重启 Oronix"
                    : "已开启全部文件访问权限";
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
            }
        }
        syncRecommendedTurnip(false);
        renderCurrentTab();
    }

    @Override
    protected void onPause() {
        WaylandServer.setForeground(this, false);
        LinuxService.removeStateListener(stateListener);
        WaylandServer.removeWindowListener(winListener);
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        LinuxService.removeStateListener(stateListener);
        WaylandServer.removeWindowListener(winListener);
        super.onDestroy();
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (UiKit.isDark(this) != p.dark || UiKit.gridColumns(this) != lastCols) {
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
            topTitle.setText("Oronix");
            topAddBtn.setVisibility(View.VISIBLE);
        } else {
            topTitle.setText("设置");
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

        /* Status Banner matching avfbox screenshot 1 */
        FrameLayout banner = UiKit.watermarkCard(
            this, p.greenBgStart, p.greenBgEnd, 20f, R.drawable.ic_check_badge, 0, 108, 10, 14);
        LinearLayout bannerInner = new LinearLayout(this);
        bannerInner.setOrientation(LinearLayout.HORIZONTAL);
        bannerInner.setGravity(Gravity.CENTER_VERTICAL);
        bannerInner.setPadding(dp(16), dp(14), dp(64), dp(14));
        bannerInner.setMinimumHeight(dp(64));

        String chipText = "lkernel · 免 Root · " + WaylandServer.gpuShortLabel(this);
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

        List<Instance> instances = InstanceStore.list(this);
        maybeAddStorageGuide(col);
        maybeAddTurnipGuide(col, instances.isEmpty());
        col.addView(UiKit.sectionHeader(this, p, instances.isEmpty() ? "实例" : "实例 · " + instances.size()));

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

            TextView et = UiKit.text(this, "暂无 Nix 实例", 16f, p.textPrimary, UiKit.SANS_BOLD);
            et.setGravity(Gravity.CENTER);
            et.setPadding(0, dp(12), 0, dp(4));
            empty.addView(et);

            TextView es = UiKit.text(this, "基于 Nix 的免 Root Linux GUI 运行环境，支持多实例并存。",
                13f, p.textSecondary, UiKit.SANS);
            es.setGravity(Gravity.CENTER);
            es.setPadding(0, 0, 0, dp(18));
            empty.addView(es);

            LinearLayout add = UiKit.tonalButton(this, "创建实例", R.drawable.ic_add, p.accentSoft, p.accentText, p.accentPressed);
            add.setOnClickListener(v -> showCreateInstanceDialog());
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
        boolean hasVk = !inst.effectiveVkIcd(this).isEmpty();
        chips.addView(UiKit.metaChip(this, p,
            hasVk ? (inst.effectiveZink(this) ? "Turnip + Zink" : "Turnip") : "wl_shm",
            R.drawable.ic_gpu, false));
        if (running) {
            int active = RunningTasksDialog.activeItemCount(inst.id);
            if (active > 0) {
                chips.addView(UiKit.clickableMetaChip(this, p,
                    DesktopLogic.formatInstanceChipLabel(active, false), R.drawable.ic_apps, false,
                    v -> RunningTasksDialog.show(this, inst.id)),
                    UiKit.lpWrap(this, 6, 0, 0, 0));
            } else {
                chips.addView(UiKit.metaChip(this, p, "已就绪", R.drawable.ic_apps, false),
                    UiKit.lpWrap(this, 6, 0, 0, 0));
            }
        } else if (inst.cachedAppCount > 0) {
            chips.addView(UiKit.metaChip(this, p, inst.cachedAppCount + " 个应用", R.drawable.ic_apps, false),
                UiKit.lpWrap(this, 6, 0, 0, 0));
        } else {
            chips.addView(UiKit.metaChip(this, p, Distro.deviceAbi(), R.drawable.ic_chip, false),
                UiKit.lpWrap(this, 6, 0, 0, 0));
        }
        bottom.addView(chips, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        LinearLayout cta;
        if (running) {
            cta = UiKit.tonalButton(this, "停止", R.drawable.ic_power, p.surfaceMuted, p.textPrimary, p.surfacePressed);
            cta.setOnClickListener(v -> LinuxService.stopInstance(this, inst.id));
        } else {
            cta = UiKit.tonalButton(this, "启动", R.drawable.ic_play, p.accentSoft, p.accentText, p.accentPressed);
            cta.setOnClickListener(v -> LinuxService.startInstance(this, inst.id));
        }
        bottom.addView(cta, UiKit.lpWrap(this, 8, 0, 0, 0));
        card.addView(bottom, blp);
        return card;
    }

    private void maybeAddStorageGuide(LinearLayout col) {
        if (Distro.hasAllFilesAccess(this) || Distro.isStorageHintDismissed(this)
            || !Distro.usesExternalStorageBinds(this, null)) {
            return;
        }
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(UiKit.roundRect(this, p.surface, 20f));
        card.setPadding(dp(16), dp(14), dp(16), dp(14));

        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = UiKit.text(this, "开启全部文件访问权限", 15f, p.textPrimary, UiKit.SANS_BOLD);
        head.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        head.addView(UiKit.pill(this, "未授权", p.accentSoft, p.accentText, 0, 22, 11f, 999f));
        card.addView(head);

        String msg = "未授权时，Android 分区存储会隐藏 /mnt/sdcard 下的文件（在 Dolphin 等文件管理器中只能看到文件夹），且拖放本地文件无法零拷贝直通。\n"
            + "若仅需共享特定目录，可在「设置 → 默认绑定挂载」中收紧为子目录。";
        TextView sub = UiKit.text(this, msg, 12.5f, p.textSecondary, UiKit.SANS);
        sub.setPadding(0, dp(6), 0, dp(12));
        card.addView(sub);

        LinearLayout btns = new LinearLayout(this);
        btns.setOrientation(LinearLayout.HORIZONTAL);
        btns.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout go = UiKit.tonalButton(this, "前往开启",
            R.drawable.ic_shield, p.accentSoft, p.accentText, p.accentPressed);
        go.setOnClickListener(v -> openStoragePermissionSettings());
        btns.addView(go);
        LinearLayout skip = UiKit.tonalButton(this, "暂不", 0, p.surfaceMuted, p.textSecondary, p.surfacePressed);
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
    }

    private void openStoragePermissionSettings() {
        pendingStorageCheck = !Distro.hasAllFilesAccess(this);
        Distro.openAllFilesAccessSettings(this, REQ_STORAGE);
    }

    private void maybeAddTurnipGuide(LinearLayout col, boolean noInstances) {
        if (!needsTurnipGuide()) return;
        boolean hasHost = Distro.hostTurnipFile(this).isFile();
        boolean hasGuest = Distro.sharedTurnipFile(this).isFile();
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(UiKit.roundRect(this, p.surface, 20f));
        card.setPadding(dp(16), dp(14), dp(16), dp(14));

        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = UiKit.text(this, "开启 Adreno GPU 硬件加速", 15f, p.textPrimary, UiKit.SANS_BOLD);
        head.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        head.addView(UiKit.pill(this, "推荐 " + recommendedTurnip, p.accentSoft, p.accentText, 0, 22, 11f, 999f));
        card.addView(head);

        String msg = "宿主（Android）：" + (hasHost ? "已安装" : "未安装")
            + " · 客体（共享 Linux）：" + (hasGuest ? "已安装" : "未安装") + "\n"
            + (noInstances && !hasGuest
                ? "建议在创建首个实例前装好双侧 Turnip（免得稍后重建图形底座）；装完一侧后可在驱动页一键同步另一侧。"
                : "安装双侧 Turnip 可启用 Vulkan 1.4 / OpenGL 4.6（否则回退 wl_shm 软渲染）；装完一侧后可在驱动页一键同步另一侧。");
        TextView sub = UiKit.text(this, msg, 12.5f, p.textSecondary, UiKit.SANS);
        sub.setPadding(0, dp(6), 0, dp(12));
        card.addView(sub);

        LinearLayout btns = new LinearLayout(this);
        btns.setOrientation(LinearLayout.HORIZONTAL);
        btns.setGravity(Gravity.CENTER_VERTICAL);
        boolean openHost = !hasHost;
        LinearLayout go = UiKit.tonalButton(this, openHost ? "下载宿主驱动" : "下载客体驱动",
            R.drawable.ic_download, p.accentSoft, p.accentText, p.accentPressed);
        go.setOnClickListener(v -> startActivity(TurnipActivity.intent(this, openHost, null)));
        btns.addView(go);
        LinearLayout skip = UiKit.tonalButton(this, "暂不", 0, p.surfaceMuted, p.textSecondary, p.surfacePressed);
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
    }

    private void openInstanceDetail(String instId) {
        Intent i = new Intent(this, InstanceDetailActivity.class);
        i.putExtra(InstanceDetailActivity.EXTRA_INSTANCE_ID, instId);
        startActivity(i);
    }

    /* ======================== TAB 1: SETTINGS ======================== */

    private View buildSettingsTab() {
        LinearLayout col = UiKit.centeredColumn(this, false);

        /* Appearance & Window Display */
        LinearLayout appCard = groupedCard();
        appCard.addView(UiKit.settingsRow(this, p, "主题", null,
            valueChevron(Distro.themeLabel(Distro.getTheme(this))), v -> pickTheme()));
        appCard.addView(UiKit.hairline(this, p, 18));
        appCard.addView(UiKit.settingsRow(this, p, "窗口状态栏",
            "Linux 图形窗口中隐藏顶部状态栏（下拉可临时显示，分屏时保持显示）",
            valueChevron(Distro.statusBarModeLabel(Distro.getStatusBarMode(this))), v -> pickStatusBarMode()));
        appCard.addView(UiKit.hairline(this, p, 18));
        String cutHint = detectCutoutHint();
        String cutSub = "挖孔/刘海深度不超过阈值时允许画面完整铺入"
            + (cutHint.isEmpty() ? "" : ("（当前：" + cutHint + "）"));
        appCard.addView(UiKit.settingsRow(this, p, "屏幕挖孔避让", cutSub,
            valueChevron(Distro.cutoutMaxDpLabel(Distro.getCutoutMaxDp(this))), v -> pickCutoutMaxDp()));
        appCard.addView(UiKit.hairline(this, p, 18));
        appCard.addView(UiKit.settingsRow(this, p, "窗口软键盘模式",
            "软键盘弹出时压缩 Linux 窗口，或悬浮覆盖在画面上方（可在单个应用中覆盖）",
            valueChevron(Distro.imeModeLabel(Distro.getImeMode(this))), v -> pickImeMode()));
        appCard.addView(UiKit.hairline(this, p, 18));
        appCard.addView(UiKit.settingsRow(this, p, "窗口返回行为",
            "Linux 图形窗口中触发系统返回时的动作（优先关闭弹出菜单，可在单个应用中覆盖）",
            valueChevron(Distro.backModeLabel(Distro.getBackMode(this))), v -> pickBackMode()));
        LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        alp.topMargin = dp(4);
        col.addView(appCard, alp);

        /* Compatibility & Security (explicit default-on toggles) */
        col.addView(UiKit.sectionHeader(this, p, "兼容性与安全（全局默认）"));
        LinearLayout compatCard = groupedCard();

        Switch glycinSw = new Switch(this);
        glycinSw.setChecked(Distro.isCompatGlycin(this));
        glycinSw.setOnCheckedChangeListener((b, on) -> {
            Distro.setCompatGlycin(this, on);
            Distro.syncAllInstalled(this);
        });
        compatCard.addView(UiKit.settingsRow(this, p, "禁用 Glycin 图片沙盒",
            "默认开启。免 Root Android 下 bwrap 不可用，跳过探测可避免 GTK4/Firefox 加载图标崩溃（可在实例或应用内覆盖）。",
            glycinSw, v -> glycinSw.toggle()));
        compatCard.addView(UiKit.hairline(this, p, 18));

        Switch sbSw = new Switch(this);
        sbSw.setChecked(Distro.isCompatSandbox(this));
        sbSw.setOnCheckedChangeListener((b, on) -> {
            Distro.setCompatSandbox(this, on);
            Distro.syncAllInstalled(this);
        });
        compatCard.addView(UiKit.settingsRow(this, p, "禁用浏览器 / Electron 内置沙盒",
            "默认开启（有安全风险）。Firefox / Electron / Chromium 的嵌套 seccomp 与 lkernel 冲突，关闭后渲染进程将共享本应用权限；若已开启全部文件访问，建议在绑定挂载中仅挂载所需子目录，日常上网建议用原生浏览器。",
            sbSw, v -> sbSw.toggle()));
        col.addView(compatCard, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        /* Defaults */
        col.addView(UiKit.sectionHeader(this, p, "默认配置"));
        LinearLayout defCard = groupedCard();
        defCard.addView(UiKit.settingsRow(this, p, "镜像源",
            Distro.mirrorLabel(this) + "（Nix 二进制缓存与引导源）",
            UiKit.chevron(this, p), v -> startActivity(new Intent(this, MirrorsActivity.class))));
        defCard.addView(UiKit.hairline(this, p, 18));
        defCard.addView(UiKit.settingsRow(this, p, "软件源",
            Distro.sourcesSummary(this) + "（软件包商店索引与 Flake 源）",
            UiKit.chevron(this, p), v -> startActivity(new Intent(this, SourcesActivity.class))));
        defCard.addView(UiKit.hairline(this, p, 18));
        String proxy = Distro.getProxy(this);
        defCard.addView(UiKit.settingsRow(this, p, "HTTP 代理",
            proxy.isEmpty() ? "跟随系统代理（留空）" : proxy,
            UiKit.chevron(this, p), v -> editSingleText("HTTP 代理", "例如 127.0.0.1:7890（留空跟随系统）", proxy, val -> {
                Distro.setProxy(this, val);
                Distro.syncAllInstalled(this);
                renderCurrentTab();
            })));
        defCard.addView(UiKit.hairline(this, p, 18));
        String lang = Distro.getLang(this);
        defCard.addView(UiKit.settingsRow(this, p, "语言环境 (LANG)",
            lang.isEmpty() ? ("默认 " + DesktopLogic.DEFAULT_LANG + "（中文需安装 glibcLocales）") : lang,
            UiKit.chevron(this, p), v -> editSingleText("语言环境 (LANG)",
                "例如 zh_CN.UTF-8（留空默认 C.UTF-8）", lang, val -> {
                    String clean = DesktopLogic.sanitizeLang(val);
                    if (!val.isEmpty() && clean.isEmpty()) {
                        Toast.makeText(this, "语言环境格式无效，例如 zh_CN.UTF-8 或 C.UTF-8", Toast.LENGTH_LONG).show();
                        return;
                    }
                    Distro.setLang(this, clean);
                    Distro.syncAllInstalled(this);
                    renderCurrentTab();
                })));
        defCard.addView(UiKit.hairline(this, p, 18));
        String[] defBinds = Distro.parseBinds(Distro.getBindsRaw(this));
        int bindCount = defBinds.length;
        boolean storageGranted = Distro.hasAllFilesAccess(this);
        boolean defUsesExt = DesktopLogic.usesExternalStorageBind(
            defBinds, Environment.getExternalStorageDirectory().getAbsolutePath());
        String bindSub = bindCount == 0 ? "无"
            : (defUsesExt && !storageGranted
                ? ("已配置 " + bindCount + " 条（含 /mnt/sdcard，需开启下方全部文件访问权限）")
                : ("已配置 " + bindCount + " 条（host:guest）"));
        defCard.addView(UiKit.settingsRow(this, p, "默认绑定挂载",
            bindSub,
            UiKit.chevron(this, p), v -> editMultiText("默认绑定挂载", Distro.defaultBinds(), Distro.getBindsRaw(this), val -> {
                Distro.setBindsRaw(this, val);
                Distro.syncAllInstalled(this);
                if (!Distro.hasAllFilesAccess(this) && DesktopLogic.usesExternalStorageBind(
                        Distro.parseBinds(val), Environment.getExternalStorageDirectory().getAbsolutePath())) {
                    Toast.makeText(this, "挂载 /mnt/sdcard 需在下方开启「全部文件访问权限」", Toast.LENGTH_LONG).show();
                }
                renderCurrentTab();
            })));
        defCard.addView(UiKit.hairline(this, p, 18));
        String icd = Distro.getVkIcd(this);
        defCard.addView(UiKit.settingsRow(this, p, "Vulkan ICD JSON",
            icd.isEmpty() ? ("自动探测 " + Distro.DEFAULT_VK_ICD) : icd,
            UiKit.chevron(this, p), v -> editSingleText("Vulkan ICD JSON", Distro.DEFAULT_VK_ICD, icd, val -> {
                Distro.setVkIcd(this, val);
                Distro.syncAllInstalled(this);
                renderCurrentTab();
            })));
        defCard.addView(UiKit.hairline(this, p, 18));
        String turnipInfo = Distro.turnipSummaryWithMeta(this, Distro.sharedTurnipFile(this),
            Distro.turnipSlot(false, null));
        defCard.addView(UiKit.settingsRow(this, p, "客体 Turnip 驱动（共享）",
            turnipInfo.isEmpty() ? "未安装 · 在线下载或导入 Linux 版" : ("已安装 · " + turnipInfo),
            UiKit.chevron(this, p), v -> startActivity(TurnipActivity.intent(this, false, null))));
        defCard.addView(UiKit.hairline(this, p, 18));
        String hostTurnipInfo = Distro.turnipSummaryWithMeta(this, Distro.hostTurnipFile(this),
            Distro.turnipSlot(true, null));
        String hostTurnipErr = Distro.hostTurnipBlockedError(this);
        String hostTurnipSub;
        if (!hostTurnipErr.isEmpty()) {
            hostTurnipSub = "已熔断 · " + hostTurnipErr;
        } else if (!hostTurnipInfo.isEmpty()) {
            hostTurnipSub = "已安装 · " + hostTurnipInfo;
        } else {
            hostTurnipSub = "未安装 · 在线下载或导入 Android 版";
        }
        defCard.addView(UiKit.settingsRow(this, p, "宿主 Turnip 驱动（Android）",
            hostTurnipSub, UiKit.chevron(this, p), v -> startActivity(TurnipActivity.intent(this, true, null))));
        defCard.addView(UiKit.hairline(this, p, 18));
        Switch zinkSw = new Switch(this);
        zinkSw.setChecked(Distro.isZinkEnabled(this));
        zinkSw.setOnCheckedChangeListener((b, on) -> {
            Distro.setZinkEnabled(this, on);
            Distro.syncAllInstalled(this);
        });
        defCard.addView(UiKit.settingsRow(this, p, "启用 Zink (OpenGL / GLES)",
            "通过 Vulkan Turnip + Kopper 垫片硬件加速 OpenGL 应用",
            zinkSw, v -> zinkSw.toggle()));
        defCard.addView(UiKit.hairline(this, p, 18));
        boolean bsCached = Distro.isBootstrapCached(this);
        defCard.addView(UiKit.settingsRow(this, p, "引导环境缓存",
            bsCached ? ("已缓存 · " + InstanceStore.formatBytes(Distro.cachedBootstrapTar(this).length())) : "未下载（创建实例时自动获取）",
            UiKit.chevron(this, p), v -> showBootstrapCacheDialog(bsCached)));
        defCard.addView(UiKit.hairline(this, p, 18));
        defCard.addView(UiKit.settingsRow(this, p, "共享 Nix 存储",
            sharedNixSizeBytes >= 0 ? ("上次统计 · " + InstanceStore.formatBytes(sharedNixSizeBytes)) : "点击查看大小或清理闲置依赖",
            UiKit.chevron(this, p), v -> showSharedNixDialog()));
        col.addView(defCard, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        /* Service & Permissions */
        col.addView(UiKit.sectionHeader(this, p, "管理服务"));
        LinearLayout svcCard = groupedCard();
        int runCnt = LinuxService.runningCount();
        RunningTasksDialog.Snapshot snap = RunningTasksDialog.collectSnapshot(null);
        boolean canOpenTasks = runCnt > 0 || snap.totalCount() > 0;
        String connSub = DesktopLogic.formatConnectionStatusSubtitle(
            runCnt, snap.windows.size(), snap.terminalCount(), snap.backgroundApps.size());
        View connTrail = canOpenTasks
            ? valueChevron("PID " + Process.myPid())
            : UiKit.text(this, "PID " + Process.myPid(), 13.5f, p.textSecondary, UiKit.SANS_MED);
        svcCard.addView(UiKit.settingsRow(this, p, "连接状态", connSub, connTrail,
            canOpenTasks ? v -> RunningTasksDialog.show(this, null) : null));
        svcCard.addView(UiKit.hairline(this, p, 18));
        svcCard.addView(UiKit.settingsRow(this, p, "图形与运行时",
            WaylandServer.gpuStatusLabel(this),
            UiKit.text(this, "lkernel", 13.5f, p.textSecondary, UiKit.SANS_MED),
            null));
        svcCard.addView(UiKit.hairline(this, p, 18));
        StructUtsname uts = Os.uname();
        svcCard.addView(UiKit.settingsRow(this, p, "宿主内核",
            uts.release + " · " + uts.machine + " · API " + Build.VERSION.SDK_INT,
            UiKit.text(this, uts.sysname, 13.5f, p.textSecondary, UiKit.SANS_MED),
            null));
        svcCard.addView(UiKit.hairline(this, p, 18));
        svcCard.addView(UiKit.settingsRow(this, p, "重启 Wayland 服务",
            "仅在窗口异常时使用，会关闭当前已打开的 Linux 窗口。",
            UiKit.chevron(this, p), v -> {
                if (!WaylandServer.isRunning()) {
                    Toast.makeText(this, "Wayland 服务未运行", Toast.LENGTH_SHORT).show();
                    return;
                }
                new AlertDialog.Builder(this)
                    .setTitle("重启 Wayland 服务？")
                    .setMessage("当前所有已打开的 Linux 图形窗口将被关闭。")
                    .setPositiveButton("重启", (d, w) -> {
                        WaylandServer.restart(this);
                        renderCurrentTab();
                    })
                    .setNegativeButton("取消", null)
                    .show();
            }));
        svcCard.addView(UiKit.hairline(this, p, 18));
        svcCard.addView(UiKit.settingsRow(this, p, "查看全部日志",
            "应用输出、Wayland logcat 与事件记录",
            UiKit.chevron(this, p), v -> {
                Intent i = new Intent(this, LogActivity.class);
                i.putExtra(LogActivity.EXTRA_INSTANCE_ID, "");
                startActivity(i);
            }));
        svcCard.addView(UiKit.hairline(this, p, 18));
        svcCard.addView(UiKit.settingsRow(this, p, "全部文件访问权限",
            storageGranted
                ? "已开启，Linux 可正常读写 /mnt/sdcard（若同时禁用浏览器沙盒，建议按需挂载子目录）"
                : "未开启。不开启时 /mnt/sdcard 仅可见文件夹、看不到文件，且拖放本地文件无法零拷贝直通",
            valueChevron(storageGranted ? "已开启" : "未开启"),
            v -> openStoragePermissionSettings()));
        if (Build.VERSION.SDK_INT >= 33) {
            svcCard.addView(UiKit.hairline(this, p, 18));
            boolean notifOk = checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED;
            svcCard.addView(UiKit.settingsRow(this, p, "通知权限",
                notifOk ? "已授权（用于前台服务与后台窗口兜底通知）" : "未授权（Android 14+ 后台弹窗通知需要此权限）",
                UiKit.chevron(this, p), v -> requestPermissions(new String[]{ Manifest.permission.POST_NOTIFICATIONS }, REQ_NOTIF)));
        }
        col.addView(svcCard, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        /* About */
        col.addView(UiKit.sectionHeader(this, p, "关于"));
        LinearLayout aboutCard = groupedCard();
        aboutCard.addView(UiKit.settingsRow(this, p, "Oronix",
            "免 Root 运行原生 Linux 图形应用（Nix · Wayland · Turnip）。",
            UiKit.text(this, appVersionName(), 13.5f, p.textSecondary, UiKit.SANS_MED),
            null));
        aboutCard.addView(UiKit.hairline(this, p, 18));
        aboutCard.addView(UiKit.settingsRow(this, p, "包名", "today.honkai.oronix", null, null));
        if (Build.VERSION.SDK_INT >= 31) {
            aboutCard.addView(UiKit.hairline(this, p, 18));
            aboutCard.addView(UiKit.settingsRow(this, p, "Android 12+ 子进程限制",
                "多开实例或大型编译被杀时，请在开发者选项中开启「停用子进程限制」。",
                UiKit.chevron(this, p), v -> {
                    try { startActivity(new Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)); }
                    catch (Throwable ignored) {}
                }));
        }
        col.addView(aboutCard, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        return col;
    }

    private LinearLayout groupedCard() {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setBackground(UiKit.roundRect(this, p.surface, 20f));
        UiKit.clipRounded(c, dp(20));
        return c;
    }

    /* ======================== DIALOGS ======================== */

    private LinearLayout valueChevron(String text) {
        LinearLayout trail = new LinearLayout(this);
        trail.setGravity(Gravity.CENTER_VERTICAL);
        trail.addView(UiKit.text(this, text, 14f, p.textSecondary, UiKit.SANS));
        trail.addView(UiKit.chevron(this, p), UiKit.lpWrap(this, 4, 0, 0, 0));
        return trail;
    }

    private String detectCutoutHint() {
        if (Build.VERSION.SDK_INT < 28 || getWindow() == null) return "";
        android.view.WindowInsets wi = getWindow().getDecorView().getRootWindowInsets();
        android.view.DisplayCutout dc = wi != null ? wi.getDisplayCutout() : null;
        if (dc == null) return "";
        float d = Math.max(0.5f, getResources().getDisplayMetrics().density);
        String[] dirs = { "左", "上", "右", "下" };
        int[] px = { dc.getSafeInsetLeft(), dc.getSafeInsetTop(), dc.getSafeInsetRight(), dc.getSafeInsetBottom() };
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 4; i++) {
            if (px[i] <= 0) continue;
            if (sb.length() > 0) sb.append(' ');
            sb.append(dirs[i]).append(' ').append((int) Math.ceil(px[i] / d)).append(" dp");
        }
        return sb.toString();
    }

    private void pickTheme() {
        String[] keys = { Distro.THEME_SYSTEM, Distro.THEME_LIGHT, Distro.THEME_DARK };
        String[] names = { "跟随系统", "浅色", "深色" };
        String cur = Distro.getTheme(this);
        int sel = 0;
        for (int i = 0; i < keys.length; i++) if (keys[i].equals(cur)) sel = i;
        new AlertDialog.Builder(this)
            .setTitle("选择主题")
            .setSingleChoiceItems(names, sel, (d, which) -> {
                Distro.setTheme(this, keys[which]);
                PortalBridge.notifyThemeChanged(this, null);
                d.dismiss();
                recreate();
            })
            .setNegativeButton("取消", null)
            .show();
    }

    private void pickStatusBarMode() {
        String[] keys = {
            DesktopLogic.STATUS_BAR_LANDSCAPE,
            DesktopLogic.STATUS_BAR_HIDE,
            DesktopLogic.STATUS_BAR_SHOW
        };
        String[] names = { "仅横屏隐藏", "始终隐藏（横竖屏）", "始终显示" };
        String cur = Distro.getStatusBarMode(this);
        int sel = 0;
        for (int i = 0; i < keys.length; i++) if (keys[i].equals(cur)) sel = i;
        new AlertDialog.Builder(this)
            .setTitle("窗口状态栏")
            .setSingleChoiceItems(names, sel, (d, which) -> {
                Distro.setStatusBarMode(this, keys[which]);
                WaylandServer.refreshDisplaySettings();
                d.dismiss();
                renderCurrentTab();
            })
            .setNegativeButton("取消", null)
            .show();
    }

    private void pickImeMode() {
        String[] keys = { DesktopLogic.IME_MODE_RESIZE, DesktopLogic.IME_MODE_OVERLAY };
        String[] names = { "压缩窗口（避让软键盘，默认）", "悬浮覆盖（不压缩画面，适合游戏/全屏应用）" };
        String cur = Distro.getImeMode(this);
        int sel = DesktopLogic.isImeOverlay(cur) ? 1 : 0;
        new AlertDialog.Builder(this)
            .setTitle("窗口软键盘模式")
            .setSingleChoiceItems(names, sel, (d, which) -> {
                Distro.setImeMode(this, keys[which]);
                WaylandServer.refreshDisplaySettings();
                d.dismiss();
                renderCurrentTab();
            })
            .setNegativeButton("取消", null)
            .show();
    }

    private void pickBackMode() {
        String[] keys = {
            DesktopLogic.BACK_MODE_ESC,
            DesktopLogic.BACK_MODE_NAV_BACK,
            DesktopLogic.BACK_MODE_BACKGROUND,
            DesktopLogic.BACK_MODE_DOUBLE_CLOSE,
            DesktopLogic.BACK_MODE_IGNORE
        };
        String[] names = {
            "发送 Esc（取消 / 退出浮层或游戏菜单，默认）",
            "页面后退（XF86Back，适合浏览器 / 文件管理器）",
            "退回后台（保留窗口运行）",
            "双击关闭窗口（子窗口单击关闭）",
            "仅关菜单 / 忽略（防绘画或游戏边缘误滑）"
        };
        String cur = Distro.getBackMode(this);
        int sel = 0;
        for (int i = 0; i < keys.length; i++) if (keys[i].equals(cur)) { sel = i; break; }
        new AlertDialog.Builder(this)
            .setTitle("窗口返回行为")
            .setSingleChoiceItems(names, sel, (d, which) -> {
                Distro.setBackMode(this, keys[which]);
                d.dismiss();
                renderCurrentTab();
            })
            .setNegativeButton("取消", null)
            .show();
    }

    private void pickCutoutMaxDp() {
        int[] vals = { 0, 36, 48, 64, DesktopLogic.CUTOUT_IGNORE_ALL };
        int cur = Distro.getCutoutMaxDp(this);
        int sel = vals.length;
        for (int i = 0; i < vals.length; i++) if (vals[i] == cur) { sel = i; break; }
        String customLbl = sel == vals.length ? ("自定义阈值（当前 " + cur + " dp）…") : "自定义阈值 (dp)…";
        String[] names = {
            "始终避让（不铺入挖孔区）",
            "挖孔 ≤ 36 dp 时铺满",
            "挖孔 ≤ 48 dp 时铺满",
            "挖孔 ≤ 64 dp 时铺满",
            "始终铺满（忽略全部挖孔）",
            customLbl
        };
        String hint = detectCutoutHint();
        String title = hint.isEmpty() ? "屏幕挖孔避让" : ("屏幕挖孔避让（" + hint + "）");
        new AlertDialog.Builder(this)
            .setTitle(title)
            .setSingleChoiceItems(names, sel, (d, which) -> {
                d.dismiss();
                if (which == vals.length) {
                    editCutoutCustomDp(cur > 0 ? cur : 48, hint);
                } else {
                    Distro.setCutoutMaxDp(this, vals[which]);
                    WaylandServer.refreshDisplaySettings();
                    renderCurrentTab();
                }
            })
            .setNegativeButton("取消", null)
            .show();
    }

    private void editCutoutCustomDp(int initial, String hint) {
        LinearLayout box = dialogBox();
        EditText et = new EditText(this);
        et.setSingleLine(true);
        et.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        et.setHint("0–" + DesktopLogic.CUTOUT_MAX_DP_LIMIT + "（0 表示始终避让）");
        et.setText(Integer.toString(initial));
        box.addView(et);
        String msg = "单边挖孔/刘海深度 ≤ 此值（dp）时忽略避让，允许画面完整铺入。"
            + (hint.isEmpty() ? "" : ("\n当前方向检测到：" + hint));
        new AlertDialog.Builder(this)
            .setTitle("自定义挖孔阈值 (dp)")
            .setMessage(msg)
            .setView(box)
            .setPositiveButton("保存", (d, w) -> {
                String raw = et.getText().toString().trim();
                int v;
                try { v = Integer.parseInt(raw); } catch (NumberFormatException e) {
                    Toast.makeText(this, "请输入 0 到 " + DesktopLogic.CUTOUT_MAX_DP_LIMIT + " 之间的整数", Toast.LENGTH_SHORT).show();
                    return;
                }
                Distro.setCutoutMaxDp(this, v);
                WaylandServer.refreshDisplaySettings();
                renderCurrentTab();
            })
            .setNegativeButton("取消", null)
            .show();
    }

    private long sharedNixSizeBytes = -1L;

    private interface TextConsumer { void accept(String val); }

    private void editSingleText(String title, String hint, String current, TextConsumer onSave) {
        editSingleText(title, hint, current, "保存", onSave);
    }

    private void editSingleText(String title, String hint, String current, String okLabel, TextConsumer onSave) {
        LinearLayout box = dialogBox();
        EditText et = new EditText(this);
        et.setSingleLine(true);
        et.setHint(hint);
        et.setText(current);
        box.addView(et);
        new AlertDialog.Builder(this)
            .setTitle(title)
            .setView(box)
            .setPositiveButton(okLabel, (d, w) -> onSave.accept(et.getText().toString().trim()))
            .setNegativeButton("取消", null)
            .show();
    }

    private void editMultiText(String title, String hint, String current, TextConsumer onSave) {
        LinearLayout box = dialogBox();
        EditText et = new EditText(this);
        et.setMinLines(3);
        et.setMaxLines(7);
        et.setHint(hint);
        et.setText(current);
        box.addView(et);
        new AlertDialog.Builder(this)
            .setTitle(title)
            .setView(box)
            .setPositiveButton("保存", (d, w) -> onSave.accept(et.getText().toString()))
            .setNegativeButton("取消", null)
            .show();
    }

    private void showCreateInstanceDialog() {
        if (!Distro.isSupportedAbi()) {
            Toast.makeText(this, "当前 CPU 架构不受支持: " + Distro.deviceAbi(), Toast.LENGTH_LONG).show();
            return;
        }
        LinearLayout box = dialogBox();
        box.addView(UiKit.text(this, "实例名称", 12.5f, p.textSecondary, UiKit.SANS_MED));
        EditText nameEt = new EditText(this);
        nameEt.setSingleLine(true);
        nameEt.setHint("Nix");
        box.addView(nameEt);
        TextView userLbl = UiKit.text(this, "用户名（留空或 root 则以 root 运行）", 12.5f, p.textSecondary, UiKit.SANS_MED);
        LinearLayout.LayoutParams ulp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ulp.topMargin = dp(10);
        box.addView(userLbl, ulp);
        EditText userEt = new EditText(this);
        userEt.setSingleLine(true);
        userEt.setHint(DesktopLogic.DEFAULT_USERNAME);
        userEt.setText(DesktopLogic.DEFAULT_USERNAME);
        box.addView(userEt);
        boolean suggestTurnip = isArm64() && !recommendedTurnip.isEmpty()
            && !Distro.sharedTurnipFile(this).isFile();
        if (suggestTurnip) {
            TextView tip = UiKit.text(this,
                "提示：尚未安装共享客体 Turnip（推荐 " + recommendedTurnip + "）。创建前安装可一次构建完图形底座，否则默认使用软件渲染，稍后需重建底座。",
                12f, p.textSecondary, UiKit.SANS);
            tip.setBackground(UiKit.roundRect(this, p.bg, 10f));
            tip.setPadding(dp(10), dp(8), dp(10), dp(8));
            LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            tlp.topMargin = dp(12);
            box.addView(tip, tlp);
        }
        AlertDialog.Builder dlg = new AlertDialog.Builder(this)
            .setTitle("创建 Nix 实例")
            .setView(box)
            .setPositiveButton("创建", (d, w) -> {
                String name = nameEt.getText().toString().trim();
                String userRaw = userEt.getText().toString().trim();
                String user = DesktopLogic.sanitizeUsername(userRaw);
                if (!userRaw.isEmpty() && !"root".equals(userRaw) && user.isEmpty()) {
                    Toast.makeText(this, "用户名格式无效或为系统保留名（仅支持小写字母、数字、_、-）", Toast.LENGTH_LONG).show();
                    return;
                }
                runWithProgress("正在创建实例", listener -> {
                    Distro.createInstance(getApplicationContext(), name, user, listener);
                });
            })
            .setNegativeButton("取消", null);
        if (suggestTurnip) {
            boolean openHost = !Distro.hostTurnipFile(this).isFile();
            dlg.setNeutralButton("先装 Turnip", (d, w) -> startActivity(TurnipActivity.intent(this, openHost, null)));
        }
        dlg.show();
    }

    private void showSharedNixDialog() {
        String[] opts = { "计算占用大小", "清理闲置依赖（GC）" };
        new AlertDialog.Builder(this)
            .setTitle("共享 Nix 存储")
            .setItems(opts, (d, which) -> {
                if (which == 0) {
                    runWithProgress("统计共享 Nix 存储", l -> {
                        l.onStage("正在扫描 /nix ...", 0);
                        sharedNixSizeBytes = Distro.sharedNixSizeBytes(getApplicationContext());
                        l.onStage("完成", 100);
                    });
                } else {
                    new AlertDialog.Builder(this)
                        .setTitle("清理闲置依赖？")
                        .setMessage("将执行 nix-collect-garbage -d，删除旧的 profile 代次、未钉住的历史软件源及孤立 TSV 索引，以及未被任何实例 profile / GC root 引用的共享包（清理后旧版源与旧版 App 将无法离线回滚；手动在 /root 下创建的 result 间接链接无法跨实例保护）。")
                        .setPositiveButton("开始清理", (d2, w2) -> runWithProgress("清理闲置依赖", l -> {
                            Distro.collectGarbage(getApplicationContext(), l);
                            sharedNixSizeBytes = -1L;
                        }))
                        .setNegativeButton("取消", null)
                        .show();
                }
            })
            .show();
    }

    private void showBootstrapCacheDialog(boolean cached) {
        List<String> opts = new ArrayList<>();
        opts.add(cached ? "重新下载引导环境缓存" : "下载引导环境缓存");
        if (cached) opts.add("删除缓存");
        new AlertDialog.Builder(this)
            .setTitle("引导环境缓存")
            .setItems(opts.toArray(new String[0]), (d, which) -> {
                if (which == 0) {
                    runWithProgress("下载引导环境", l -> {
                        Distro.ensureBootstrapTar(getApplicationContext(), true, l);
                        l.onStage("下载完成", 100);
                    });
                } else {
                    Distro.deleteBootstrapCache(this);
                    renderCurrentTab();
                    Toast.makeText(this, "已删除缓存", Toast.LENGTH_SHORT).show();
                }
            })
            .show();
    }

    @Override
    public void onRequestPermissionsResult(int req, String[] perms, int[] grants) {
        super.onRequestPermissionsResult(req, perms, grants);
        if (req == REQ_NOTIF || req == REQ_STORAGE) {
            if (req == REQ_STORAGE && pendingStorageCheck) {
                pendingStorageCheck = false;
                if (Distro.hasAllFilesAccess(this)) {
                    Toast.makeText(this, "已开启存储访问权限", Toast.LENGTH_SHORT).show();
                } else {
                    Toast.makeText(this, "未授予存储权限，可在系统应用设置中手动开启", Toast.LENGTH_LONG).show();
                }
            }
            renderCurrentTab();
        }
    }

    private interface ProgressTask { void run(Distro.InstallListener listener) throws Exception; }

    private void runWithProgress(String title, ProgressTask task) {
        runWithProgress(title, task, null);
    }

    private void runWithProgress(String title, ProgressTask task, Runnable onDone) {
        LinearLayout box = dialogBox();
        TextView msg = UiKit.text(this, "准备中...", 13.5f, p.textSecondary, UiKit.SANS);
        box.addView(msg);
        ProgressBar pb = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        pb.setMax(100);
        pb.setIndeterminate(true);
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        plp.topMargin = dp(14);
        box.addView(pb, plp);

        AlertDialog dlg = new AlertDialog.Builder(this)
            .setTitle(title)
            .setView(box)
            .setCancelable(false)
            .create();
        dlg.show();

        new Thread(() -> {
            try {
                task.run((text, pct) -> runOnUiThread(() -> {
                    msg.setText(text);
                    pb.setIndeterminate(pct <= 0);
                    if (pct > 0) pb.setProgress(Math.min(100, pct));
                }));
                runOnUiThread(() -> {
                    if (dlg.isShowing()) dlg.dismiss();
                    renderCurrentTab();
                    if (onDone != null) onDone.run();
                });
            } catch (Throwable t) {
                runOnUiThread(() -> {
                    if (dlg.isShowing()) dlg.dismiss();
                    renderCurrentTab();
                    new AlertDialog.Builder(this)
                        .setTitle("操作失败")
                        .setMessage(t.getMessage() != null ? t.getMessage() : t.toString())
                        .setPositiveButton("确定", null)
                        .show();
                });
            }
        }, "OronixTask").start();
    }

    private LinearLayout dialogBox() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(22), dp(14), dp(22), dp(6));
        return box;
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
        return "0.2.4";
    }

    @SuppressWarnings("deprecation")
    private PackageInfo getPackageInfoLegacy(PackageManager pm) throws PackageManager.NameNotFoundException {
        return pm.getPackageInfo(getPackageName(), 0);
    }
}
