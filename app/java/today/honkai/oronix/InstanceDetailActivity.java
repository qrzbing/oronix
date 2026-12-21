package today.honkai.oronix;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

public final class InstanceDetailActivity extends Activity {
    static final String EXTRA_INSTANCE_ID = "instance_id";

    private static final int FILTER_ALL = 0;
    private static final int FILTER_GUI = 1;
    private static final int FILTER_TERM = 2;
    private static final int REQ_IMPORT_TURNIP = 304;
    private static final int REQ_STORAGE = 305;
    private static final int REQ_EXPORT_TEMPLATE = 306;

    private UiKit.Palette p;
    private String instanceId;
    private int lastCols = 1;
    private boolean pendingStorageCheck;
    private TemplateLogic.TemplateSpec pendingExportTemplate;
    private int filterMode = FILTER_ALL;
    private boolean showHidden = false;
    private String searchQuery = "";

    private TextView collapsedTitle;
    private TextView bigTitle;
    private TextView bigSub;
    private LinearLayout heroHost;
    private TextView appsHeader;
    private LinearLayout appsContainer;
    private ImageView clearSearchBtn;

    private List<AppCatalog.LinuxApp> allApps = new ArrayList<>();
    private final Map<String, Bitmap> iconMap = new HashMap<>();
    private final Runnable stateListener = this::refreshHero;
    private final WaylandServer.WindowListener winListener = new WaylandServer.WindowListener() {
        @Override public void onWindowOpened(int winId, String title, String appId, String instanceId) {}
        @Override public void onWindowClosed(int winId) {}
        @Override public void onWindowChanged(int winId) {
            if (!isFinishing() && !isDestroyed()) refreshHero();
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        p = UiKit.applyThemeAndBars(this);
        lastCols = UiKit.gridColumns(this);
        instanceId = getIntent() != null ? getIntent().getStringExtra(EXTRA_INSTANCE_ID) : null;
        Instance inst = InstanceStore.find(this, instanceId);
        if (inst == null) {
            Toast.makeText(this, "实例不存在", Toast.LENGTH_SHORT).show();
            finish();
            return;
        }

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(p.bg);

        /* --- Top App Bar --- */
        FrameLayout topBar = new FrameLayout(this);
        topBar.setMinimumHeight(dp(52));

        ImageView back = UiKit.iconButton(this, p, R.drawable.ic_back, p.textPrimary, "返回");
        FrameLayout.LayoutParams blp = new FrameLayout.LayoutParams(dp(40), dp(40), Gravity.START | Gravity.CENTER_VERTICAL);
        blp.setMarginStart(dp(8));
        back.setOnClickListener(v -> finish());
        topBar.addView(back, blp);

        collapsedTitle = UiKit.text(this, inst.name, 17f, p.textPrimary, UiKit.SANS_BOLD);
        UiKit.ellipsizeSingle(collapsedTitle);
        collapsedTitle.setAlpha(0f);
        FrameLayout.LayoutParams ctlp = new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER);
        ctlp.setMarginStart(dp(56));
        ctlp.setMarginEnd(dp(100));
        topBar.addView(collapsedTitle, ctlp);

        LinearLayout rightActs = new LinearLayout(this);
        rightActs.setOrientation(LinearLayout.HORIZONTAL);
        rightActs.setGravity(Gravity.CENTER_VERTICAL);
        ImageView gear = UiKit.iconButton(this, p, R.drawable.ic_settings, p.textPrimary, "实例设置");
        gear.setOnClickListener(v -> showInstanceSettings());
        ImageView more = UiKit.iconButton(this, p, R.drawable.ic_more, p.textPrimary, "更多");
        more.setOnClickListener(this::showOverflowMenu);
        rightActs.addView(gear);
        rightActs.addView(more, UiKit.lpWrap(this, 2, 0, 0, 0));
        FrameLayout.LayoutParams rlp = new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.END | Gravity.CENTER_VERTICAL);
        rlp.setMarginEnd(dp(8));
        topBar.addView(rightActs, rlp);

        root.addView(topBar, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        /* --- Scroll Body --- */
        ScrollView scroll = new ScrollView(this);
        scroll.setClipToPadding(false);
        scroll.setOnScrollChangeListener((v, sx, sy, osx, osy) -> {
            float start = dp(32), end = dp(84);
            float a = Math.max(0f, Math.min(1f, (sy - start) / (end - start)));
            collapsedTitle.setAlpha(a);
            float inv = 1f - a * 0.65f;
            if (bigTitle != null) bigTitle.setAlpha(inv);
            if (bigSub != null) bigSub.setAlpha(inv);
        });

        LinearLayout col = UiKit.centeredColumn(this, true);

        bigTitle = UiKit.text(this, inst.name, 28f, p.textPrimary, UiKit.SANS_BOLD);
        bigTitle.setPadding(dp(2), dp(8), dp(2), dp(2));
        col.addView(bigTitle);

        bigSub = UiKit.text(this, inst.distroLabel() + "  ·  " + inst.id, 13.5f, p.textSecondary, UiKit.SANS);
        bigSub.setPadding(dp(2), 0, dp(2), dp(16));
        col.addView(bigSub);

        heroHost = new LinearLayout(this);
        heroHost.setOrientation(LinearLayout.VERTICAL);
        col.addView(heroHost, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        /* Apps Section Header */
        LinearLayout appHdr = new LinearLayout(this);
        appHdr.setOrientation(LinearLayout.HORIZONTAL);
        appHdr.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams ahlp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ahlp.topMargin = dp(20);
        ahlp.bottomMargin = dp(10);

        appsHeader = UiKit.text(this, "应用", 13.5f, p.textSecondary, UiKit.SANS_MED);
        appsHeader.setPadding(dp(4), 0, 0, 0);
        appHdr.addView(appsHeader, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        ImageView storeBtn = UiKit.iconButton(this, p, R.drawable.ic_box, p.textPrimary, "软件包商店");
        storeBtn.setOnClickListener(v -> StoreActivity.open(this, inst.id));
        if (!new File(inst.rootfsDir(), "usr/bin/nix").exists()) storeBtn.setVisibility(View.GONE);
        ImageView tuneBtn = UiKit.iconButton(this, p, R.drawable.ic_tune, p.textPrimary, "筛选");
        tuneBtn.setOnClickListener(this::showFilterMenu);
        ImageView refBtn = UiKit.iconButton(this, p, R.drawable.ic_refresh, p.textPrimary, "刷新应用列表");
        refBtn.setOnClickListener(v -> scanApps(true));
        ImageView addAppBtn = UiKit.iconButton(this, p, R.drawable.ic_add, p.textPrimary, "添加自定义应用");
        addAppBtn.setOnClickListener(v -> showAddCustomAppDialog(null));
        appHdr.addView(storeBtn);
        appHdr.addView(tuneBtn, UiKit.lpWrap(this, 2, 0, 0, 0));
        appHdr.addView(refBtn, UiKit.lpWrap(this, 2, 0, 0, 0));
        appHdr.addView(addAppBtn, UiKit.lpWrap(this, 2, 0, 0, 0));
        col.addView(appHdr, ahlp);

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
        searchEt.setHint("搜索应用或命令");
        searchEt.setHintTextColor(p.textTertiary);
        searchEt.setTextColor(p.textPrimary);
        searchEt.setTextSize(14.5f);
        searchEt.setTypeface(UiKit.SANS);
        searchEt.setPadding(dp(10), dp(6), dp(6), dp(6));
        searchEt.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void afterTextChanged(Editable s) {
                searchQuery = s != null ? s.toString().trim().toLowerCase(Locale.getDefault()) : "";
                clearSearchBtn.setVisibility(searchQuery.isEmpty() ? View.GONE : View.VISIBLE);
                renderApps();
            }
        });
        searchBar.addView(searchEt, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        clearSearchBtn = UiKit.iconButton(this, p, R.drawable.ic_close, p.textTertiary, "清空搜索");
        clearSearchBtn.setLayoutParams(new LinearLayout.LayoutParams(dp(34), dp(34)));
        clearSearchBtn.setPadding(dp(8), dp(8), dp(8), dp(8));
        clearSearchBtn.setVisibility(View.GONE);
        clearSearchBtn.setOnClickListener(v -> searchEt.setText(""));
        searchBar.addView(clearSearchBtn);

        LinearLayout.LayoutParams sblp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sblp.bottomMargin = dp(12);
        col.addView(searchBar, sblp);

        appsContainer = new LinearLayout(this);
        appsContainer.setOrientation(LinearLayout.VERTICAL);
        col.addView(appsContainer, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        scroll.addView(col);
        root.addView(scroll, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        setContentView(root);

        UiKit.applySystemBarInsets(root, (l, t, r, b) -> {
            topBar.setPadding(l, t + dp(4), r, dp(4));
            scroll.setPadding(l, 0, r, b + dp(12));
        });

        refreshHero();
        scanApps(false);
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
        refreshHero();
        if (!AppCatalog.isCached(instanceId)) scanApps(false);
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
        }
    }

    private void refreshHero() {
        Instance inst = InstanceStore.find(this, instanceId);
        if (inst == null) { finish(); return; }
        bigTitle.setText(inst.name);
        collapsedTitle.setText(inst.name);
        String scaleSub = inst.scale120 > 0 ? ("  ·  " + DesktopLogic.formatScale(inst.scale120)) : "";
        bigSub.setText(inst.distroLabel() + "  ·  " + inst.id + scaleSub);

        boolean running = LinuxService.isRunning(inst.id);
        heroHost.removeAllViews();

        FrameLayout card = running
            ? UiKit.watermarkCard(this, p.greenBgStart, p.greenBgEnd, 22f, R.drawable.ic_check_badge, 0, 128, 18, 28)
            : UiKit.watermarkCard(this, p.surface, p.surface, 22f, R.drawable.ic_power, p.watermarkMuted, 132, 20, 32);

        LinearLayout inner = new LinearLayout(this);
        inner.setOrientation(LinearLayout.VERTICAL);
        inner.setPadding(dp(20), dp(18), dp(20), dp(18));

        TextView st = UiKit.text(this, running ? "运行中" : "已关机", 20f,
            running ? p.greenBtnText : p.textPrimary, UiKit.SANS_BOLD);
        inner.addView(st);

        LinearLayout chips = new LinearLayout(this);
        chips.setOrientation(LinearLayout.HORIZONTAL);
        chips.setGravity(Gravity.CENTER_VERTICAL);
        boolean hasVk = !inst.effectiveVkIcd(this).isEmpty();
        chips.addView(UiKit.metaChip(this, p,
            hasVk ? (inst.effectiveZink(this) ? "Turnip + Zink" : "Turnip") : "wl_shm",
            R.drawable.ic_gpu, running));
        String effUser = inst.effectiveUsername();
        chips.addView(UiKit.metaChip(this, p,
            inst.fakeRoot ? "fake-root" : (effUser.isEmpty() ? "普通用户" : effUser), R.drawable.ic_shield, running),
            UiKit.lpWrap(this, 6, 0, 0, 0));
        if (running) {
            int ac = RunningTasksDialog.activeItemCount(inst.id);
            chips.addView(UiKit.clickableMetaChip(this, p,
                DesktopLogic.formatInstanceChipLabel(ac, true), R.drawable.ic_apps, true,
                v -> RunningTasksDialog.show(this, inst.id)),
                UiKit.lpWrap(this, 6, 0, 0, 0));
        }
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        clp.topMargin = dp(10);
        inner.addView(chips, clp);

        LinearLayout btns = new LinearLayout(this);
        btns.setOrientation(LinearLayout.HORIZONTAL);
        btns.setGravity(Gravity.CENTER_VERTICAL);
        if (running) {
            LinearLayout stopBtn = UiKit.tonalButton(this, "关机", R.drawable.ic_power, p.greenBtnBg, p.greenBtnText, p.greenPill);
            stopBtn.setOnClickListener(v -> LinuxService.stopInstance(this, inst.id));
            LinearLayout restartBtn = UiKit.tonalButton(this, "重启", R.drawable.ic_refresh, p.greenBtnBg, p.greenBtnText, p.greenPill);
            restartBtn.setOnClickListener(v -> LinuxService.restartInstance(this, inst.id));
            LinearLayout termBtn = UiKit.tonalButton(this, "终端", R.drawable.ic_terminal, p.greenBtnBg, p.greenBtnText, p.greenPill);
            termBtn.setOnClickListener(v -> openTerminal(inst.id));
            btns.addView(stopBtn);
            btns.addView(restartBtn, UiKit.lpWrap(this, 8, 0, 0, 0));
            btns.addView(termBtn, UiKit.lpWrap(this, 8, 0, 0, 0));
        } else {
            LinearLayout startBtn = UiKit.tonalButton(this, "启动", R.drawable.ic_play, p.accentSoft, p.accentText, p.accentPressed);
            startBtn.setOnClickListener(v -> LinuxService.startInstance(this, inst.id));
            LinearLayout termBtn = UiKit.tonalButton(this, "终端", R.drawable.ic_terminal, p.surfaceMuted, p.textPrimary, p.surfacePressed);
            termBtn.setOnClickListener(v -> openTerminal(inst.id));
            btns.addView(startBtn);
            btns.addView(termBtn, UiKit.lpWrap(this, 8, 0, 0, 0));
        }
        LinearLayout.LayoutParams btlp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        btlp.topMargin = dp(16);
        inner.addView(btns, btlp);

        card.addView(inner, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        heroHost.addView(card, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        if (!Distro.hasAllFilesAccess(this) && !Distro.isStorageHintDismissed(this)
                && Distro.usesExternalStorageBinds(this, inst)) {
            LinearLayout banner = new LinearLayout(this);
            banner.setOrientation(LinearLayout.VERTICAL);
            banner.setBackground(UiKit.roundRect(this, p.surface, 16f));
            banner.setPadding(dp(16), dp(12), dp(16), dp(12));
            banner.addView(UiKit.text(this, "未开启全部文件访问权限", 14f, p.textPrimary, UiKit.SANS_BOLD));
            TextView sub = UiKit.text(this,
                "未授权时 /mnt/sdcard 仅可见文件夹、看不到文件，且分屏拖放本地文件无法零拷贝直通。",
                12.5f, p.textSecondary, UiKit.SANS);
            sub.setPadding(0, dp(4), 0, dp(10));
            banner.addView(sub);
            LinearLayout bRow = new LinearLayout(this);
            bRow.setOrientation(LinearLayout.HORIZONTAL);
            bRow.setGravity(Gravity.CENTER_VERTICAL);
            LinearLayout go = UiKit.tonalButton(this, "前往开启",
                R.drawable.ic_shield, p.accentSoft, p.accentText, p.accentPressed);
            go.setOnClickListener(v -> openStoragePermissionSettings());
            bRow.addView(go);
            LinearLayout skip = UiKit.tonalButton(this, "暂不", 0, p.surfaceMuted, p.textSecondary, p.surfacePressed);
            skip.setOnClickListener(v -> {
                Distro.setStorageHintDismissed(this, true);
                refreshHero();
            });
            bRow.addView(skip, UiKit.lpWrap(this, 8, 0, 0, 0));
            banner.addView(bRow);
            LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            slp.topMargin = dp(10);
            heroHost.addView(banner, slp);
        }

        int flakeSt = Distro.checkFlakeTemplateStatus(this, inst);
        if (flakeSt != MirrorLogic.FLAKE_OK) {
            boolean custom = flakeSt == MirrorLogic.FLAKE_CUSTOM_AVAILABLE;
            LinearLayout banner = new LinearLayout(this);
            banner.setOrientation(LinearLayout.VERTICAL);
            banner.setBackground(UiKit.rippleRound(this, p.accentSoft, p.accentPressed, 16f));
            banner.setPadding(dp(16), dp(12), dp(16), dp(12));
            banner.setClickable(true);
            banner.setFocusable(true);
            banner.addView(UiKit.text(this,
                custom ? "内置图形底座模板有新版本" : "图形底座模板已更新",
                14f, p.accentText, UiKit.SANS_BOLD));
            TextView sub = UiKit.text(this,
                custom ? "已保留你的自定义 flake.nix，点此查看或切换为新版模板。"
                    : "已自动同步最新 flake.nix，点此重建图形底座以生效。",
                12.5f, p.textSecondary, UiKit.SANS);
            sub.setPadding(0, dp(2), 0, 0);
            banner.addView(sub);
            banner.setOnClickListener(v -> {
                if (custom) showCustomFlakeUpdateDialog(inst);
                else installRuntimeBase(inst);
            });
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            blp.topMargin = dp(10);
            heroHost.addView(banner, blp);
        }
    }

    private void showCustomFlakeUpdateDialog(Instance inst) {
        new AlertDialog.Builder(this)
            .setTitle("内置 flake.nix 模板已更新")
            .setMessage("当前实例的 flake.nix 包含自定义修改，未自动覆盖。你可以替换为新版模板并重建图形底座，或打开编辑器自行合并。")
            .setPositiveButton("替换并重建", (d, w) -> {
                try {
                    Distro.applyBundledFlakeTemplate(this, inst);
                    installRuntimeBase(inst);
                } catch (IOException e) {
                    Toast.makeText(this, "更新模板失败：" + e.getMessage(), Toast.LENGTH_LONG).show();
                }
            })
            .setNeutralButton("编辑 flake.nix", (d, w) ->
                ConfigEditorActivity.open(this, inst.id, MirrorLogic.FLAKE_NIX_PATH))
            .setNegativeButton("忽略此版本", (d, w) -> {
                Distro.dismissFlakeTemplateUpdate(this, inst);
                refreshHero();
            })
            .show();
    }

    private void scanApps(boolean force) {
        Instance inst = InstanceStore.find(this, instanceId);
        if (inst == null) return;
        new Thread(() -> {
            List<AppCatalog.LinuxApp> list = AppCatalog.scan(inst, force);
            int visCount = 0;
            for (AppCatalog.LinuxApp a : list) {
                if (AppCatalog.isVisible(inst, a)) visCount++;
            }
            if (inst.cachedAppCount != visCount) {
                inst.cachedAppCount = visCount;
                InstanceStore.save(getApplicationContext());
            }
            runOnUiThread(() -> {
                if (isDestroyed()) return;
                allApps = list;
                renderApps();
                if (force) Toast.makeText(this, "已扫描 " + list.size() + " 个应用条目", Toast.LENGTH_SHORT).show();
            });
        }, "ScanApps").start();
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
                String hay = (a.name + " " + a.execBase + " " + a.key + " " + a.execClean).toLowerCase(Locale.getDefault());
                if (!hay.contains(searchQuery)) continue;
            }
            filtered.add(a);
        }
        appsHeader.setText(filtered.isEmpty() ? "应用" : ("应用  ·  " + filtered.size()));
        appsContainer.removeAllViews();

        if (filtered.isEmpty()) {
            LinearLayout empty = new LinearLayout(this);
            empty.setOrientation(LinearLayout.VERTICAL);
            empty.setGravity(Gravity.CENTER_HORIZONTAL);
            empty.setBackground(UiKit.roundRect(this, p.surface, 20f));
            empty.setPadding(dp(24), dp(36), dp(24), dp(32));

            ImageView iv = new ImageView(this);
            iv.setImageResource(R.drawable.ic_apps);
            iv.setImageTintList(ColorStateList.valueOf(p.textTertiary));
            empty.addView(iv, new LinearLayout.LayoutParams(dp(36), dp(36)));

            TextView t = UiKit.text(this, searchQuery.isEmpty() ? "暂未发现应用" : "没有匹配的应用",
                15.5f, p.textPrimary, UiKit.SANS_BOLD);
            t.setGravity(Gravity.CENTER);
            t.setPadding(0, dp(12), 0, dp(4));
            empty.addView(t);

            TextView s = UiKit.text(this,
                searchQuery.isEmpty() ? "可在终端安装软件后点右上角刷新，或点 + 手动添加命令。" : "尝试更换关键词或调整筛选条件。",
                13f, p.textSecondary, UiKit.SANS);
            s.setGravity(Gravity.CENTER);
            empty.addView(s);

            appsContainer.addView(empty, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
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
            tag = "已隐藏";
        } else if (hasOv) {
            boolean hasSc = ov.scale120 > 0;
            String oLbl = DesktopLogic.ORIENT_LANDSCAPE.equals(ov.orientation) ? "横屏"
                : (DesktopLogic.ORIENT_PORTRAIT.equals(ov.orientation) ? "竖屏" : "");
            if (hasSc && !oLbl.isEmpty()) tag = DesktopLogic.formatScale(ov.scale120) + " " + oLbl.charAt(0);
            else if (hasSc) tag = DesktopLogic.formatScale(ov.scale120);
            else if (!oLbl.isEmpty()) tag = oLbl;
            else tag = "已定制";
            tagBg = p.accentSoft; tagFg = p.accentText;
        } else if (app.custom) {
            tag = "自定义";
        } else if (app.terminal) {
            tag = "终端";
        } else {
            tag = "GUI";
        }
        card.addView(UiKit.pill(this, tag, tagBg, tagFg, 0, 24, 11f, 999f));

        ImageView dots = UiKit.iconButton(this, p, R.drawable.ic_dots, p.textTertiary, "操作");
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

    private void showOverflowMenu(View anchor) {
        Instance inst = InstanceStore.find(this, instanceId);
        if (inst == null) return;
        PopupMenu pm = new PopupMenu(this, anchor);
        pm.getMenu().add(0, 1, 0, "打开终端");
        boolean hasNix = new File(inst.rootfsDir(), "usr/bin/nix").exists();
        if (hasNix) {
            pm.getMenu().add(0, 6, 1, "软件包商店");
            pm.getMenu().add(0, 10, 2, "应用安装模板");
            pm.getMenu().add(0, 11, 3, "导出为模板");
        }
        pm.getMenu().add(0, 9, 4, "更新/修复图形底座");
        pm.getMenu().add(0, 8, 5, "编辑配置文件");
        pm.getMenu().add(0, 12, 6, "SSH 密钥注入");
        pm.getMenu().add(0, 2, 7, "查看日志");
        pm.getMenu().add(0, 3, 8, "快捷方式权限设置");
        pm.getMenu().add(0, 4, 9, "重置实例");
        pm.getMenu().add(0, 5, 10, "删除实例");
        pm.setOnMenuItemClickListener(item -> {
            int id = item.getItemId();
            if (id == 1) openTerminal(inst.id);
            else if (id == 6) StoreActivity.open(this, inst.id);
            else if (id == 10) showApplyTemplateDialog(inst);
            else if (id == 11) showExportTemplateDialog(inst);
            else if (id == 9) installRuntimeBase(inst);
            else if (id == 8) ConfigEditorActivity.open(this, inst.id, null);
            else if (id == 12) showSshKeysDialog(inst);
            else if (id == 2) {
                Intent i = new Intent(this, LogActivity.class);
                i.putExtra(LogActivity.EXTRA_INSTANCE_ID, inst.id);
                startActivity(i);
            } else if (id == 3) {
                openAppDetailsSettings();
            } else if (id == 4) {
                confirmReset(inst);
            } else if (id == 5) {
                confirmDelete(inst);
            }
            return true;
        });
        pm.show();
    }

    private void showFilterMenu(View anchor) {
        PopupMenu pm = new PopupMenu(this, anchor);
        pm.getMenu().add(0, 1, 0, (filterMode == FILTER_ALL ? "✓ " : "") + "全部应用");
        pm.getMenu().add(0, 2, 1, (filterMode == FILTER_GUI ? "✓ " : "") + "仅图形应用");
        pm.getMenu().add(0, 3, 2, (filterMode == FILTER_TERM ? "✓ " : "") + "仅终端应用");
        pm.getMenu().add(0, 4, 3, (showHidden ? "✓ " : "") + "显示隐藏项");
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
        pm.getMenu().add(0, 1, 0, "启动");
        pm.getMenu().add(0, 2, 1, "固定到桌面");
        pm.getMenu().add(0, 3, 2, "编辑显示与启动设置");
        boolean hidden = !AppCatalog.isVisible(inst, app);
        if (!app.hiddenByDefault) pm.getMenu().add(0, 4, 3, hidden ? "取消隐藏" : "隐藏");
        if (app.custom) pm.getMenu().add(0, 5, 4, "删除自定义应用");
        pm.setOnMenuItemClickListener(item -> {
            int id = item.getItemId();
            if (id == 1) {
                launchApp(inst, app);
            } else if (id == 2) {
                Bitmap bmp = iconMap.get(app.key);
                if (bmp == null) bmp = AppCatalog.getCachedIcon(this, inst, app);
                boolean ok = AppCatalog.pinShortcut(this, inst, app, bmp);
                if (!ok) {
                    new AlertDialog.Builder(this)
                        .setTitle("无法固定到桌面")
                        .setMessage("当前桌面不支持或未授予「创建桌面快捷方式」权限。")
                        .setPositiveButton("前往设置", (d, w) -> openAppDetailsSettings())
                        .setNegativeButton("取消", null)
                        .show();
                }
            } else if (id == 3) {
                showEditAppDialog(inst, app);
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

    private void showEditAppDialog(Instance inst, AppCatalog.LinuxApp app) {
        Instance.AppOverride cur = inst.appOverrides.get(app.key);
        if (cur == null) cur = new Instance.AppOverride();

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(12), dp(20), dp(4));

        TextView note = UiKit.text(this, recipeDescription(app, cur.recipe), 12f, p.textSecondary, UiKit.SANS);
        note.setBackground(UiKit.roundRect(this, p.bg, 10f));
        note.setPadding(dp(10), dp(8), dp(10), dp(8));
        box.addView(note);

        Spinner recipeSpin = null;
        if (!app.terminal || app.recipe != DesktopLogic.RECIPE_NONE || !cur.recipe.isEmpty()) {
            box.addView(fieldLabel("启动配方"));
            recipeSpin = recipeSpinner(cur.recipe, app);
            recipeSpin.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
                @Override public void onItemSelected(AdapterView<?> parent, View v, int pos, long id) {
                    note.setText(recipeDescription(app, recipeValue(pos)));
                }
                @Override public void onNothingSelected(AdapterView<?> parent) {}
            });
            box.addView(recipeSpin);
        }

        int sysS120 = WaylandServer.scale120FromDensity(getResources().getDisplayMetrics().density);
        int inheritedS120 = inst.scale120 > 0 ? inst.scale120 : sysS120;
        String inhLabel = inst.scale120 > 0
            ? ("跟随实例（当前 " + DesktopLogic.formatScale(inst.scale120) + "）")
            : ("跟随系统（当前 " + DesktopLogic.formatScale(sysS120) + "）");
        int[] scaleVals = buildScaleValues(cur.scale120);
        Spinner scaleSpin = null;
        if (!app.terminal) {
            box.addView(fieldLabel("显示缩放（Wayland 窗口）"));
            scaleSpin = scaleSpinner(scaleVals, cur.scale120, inhLabel);
            box.addView(scaleSpin);
        }

        box.addView(fieldLabel("启动方向"));
        Spinner orientSpin = orientationSpinner(cur.orientation);
        box.addView(orientSpin);

        if (scaleSpin != null) {
            TextView previewTv = UiKit.text(this, "", 12f, p.textTertiary, UiKit.SANS);
            previewTv.setPadding(dp(2), dp(2), dp(2), dp(4));
            box.addView(previewTv);
            Spinner scRef = scaleSpin;
            Runnable updatePreview = () -> {
                int selS = scaleVals[scRef.getSelectedItemPosition()];
                int effS = selS > 0 ? selS : inheritedS120;
                String selO = orientationValue(orientSpin.getSelectedItemPosition());
                int[] wh = physicalScreenSize();
                previewTv.setText(DesktopLogic.formatLogicalPreview(wh[0], wh[1], effS, selO));
            };
            AdapterView.OnItemSelectedListener l = new AdapterView.OnItemSelectedListener() {
                @Override public void onItemSelected(AdapterView<?> parent, View v, int pos, long id) { updatePreview.run(); }
                @Override public void onNothingSelected(AdapterView<?> parent) {}
            };
            scaleSpin.setOnItemSelectedListener(l);
            orientSpin.setOnItemSelectedListener(l);
            updatePreview.run();
        }

        Spinner imeModeSpin = null;
        Spinner autoImeSpin = null;
        Spinner backModeSpin = null;
        if (!app.terminal) {
            box.addView(fieldLabel("软键盘布局（Wayland 窗口）"));
            imeModeSpin = imeModeSpinner(cur.imeMode);
            box.addView(imeModeSpin);

            box.addView(fieldLabel("自动弹出软键盘"));
            autoImeSpin = autoImeSpinner(cur.disableAutoIme);
            box.addView(autoImeSpin);

            box.addView(fieldLabel("返回键行为（Wayland 窗口）"));
            backModeSpin = backModeSpinner(cur.backMode);
            box.addView(backModeSpin);
        }

        box.addView(fieldLabel("附加启动参数"));
        EditText argsEt = new EditText(this);
        argsEt.setSingleLine(true);
        argsEt.setHint("例如 --disable-gpu --scale=1.5");
        argsEt.setText(cur.extraArgs);
        box.addView(argsEt);

        box.addView(fieldLabel("环境变量（每行 KEY=VALUE）"));
        EditText envEt = new EditText(this);
        envEt.setMinLines(2);
        envEt.setMaxLines(5);
        envEt.setHint("例如\nLANG=zh_CN.UTF-8\nGSK_RENDERER=vulkan");
        envEt.setTypeface(Typeface.MONOSPACE);
        envEt.setTextSize(13f);
        envEt.setText(cur.extraEnv);
        box.addView(envEt);

        box.addView(fieldLabel("禁用 Glycin 图片沙盒"));
        Spinner gSpin = triSpinner(cur.compatGlycin, inst.effectiveCompatGlycin(this));
        box.addView(gSpin);

        box.addView(fieldLabel("禁用浏览器 / Electron 内置沙盒"));
        Spinner sSpin = triSpinner(cur.compatSandbox, inst.effectiveCompatSandbox(this));
        box.addView(sSpin);

        ScrollView sv = new ScrollView(this);
        sv.addView(box);
        Instance.AppOverride base = cur;
        Spinner finalScaleSpin = scaleSpin;
        Spinner finalRecipeSpin = recipeSpin;
        Spinner finalImeModeSpin = imeModeSpin;
        Spinner finalAutoImeSpin = autoImeSpin;
        Spinner finalBackModeSpin = backModeSpin;
        new AlertDialog.Builder(this)
            .setTitle(app.name)
            .setView(sv)
            .setPositiveButton("保存", (d, w) -> {
                if (finalScaleSpin != null) base.scale120 = scaleVals[finalScaleSpin.getSelectedItemPosition()];
                if (finalRecipeSpin != null) base.recipe = recipeValue(finalRecipeSpin.getSelectedItemPosition());
                base.orientation = orientationValue(orientSpin.getSelectedItemPosition());
                if (finalImeModeSpin != null) base.imeMode = imeModeValue(finalImeModeSpin.getSelectedItemPosition());
                if (finalAutoImeSpin != null) base.disableAutoIme = finalAutoImeSpin.getSelectedItemPosition() == 1;
                if (finalBackModeSpin != null) base.backMode = backModeValue(finalBackModeSpin.getSelectedItemPosition());
                base.extraArgs = argsEt.getText().toString().trim();
                base.extraEnv = envEt.getText().toString();
                base.compatGlycin = triValue(gSpin.getSelectedItemPosition());
                base.compatSandbox = triValue(sSpin.getSelectedItemPosition());
                if (base.isEmpty()) inst.appOverrides.remove(app.key);
                else inst.appOverrides.put(app.key, base);
                InstanceStore.save(this);
                WaylandServer.refreshAppOverrides(inst);
                renderApps();
            })
            .setNeutralButton("预览脚本", (d, w) -> {
                String rKey = finalRecipeSpin != null ? recipeValue(finalRecipeSpin.getSelectedItemPosition()) : base.recipe;
                int effRecipe = DesktopLogic.resolveRecipe(app.recipe, rKey);
                String preview = DesktopLogic.buildLaunchScript(
                    app.execClean, app.execBase, app.wmClass, app.key, effRecipe, app.workDir, inst.fakeRoot,
                    triValue(gSpin.getSelectedItemPosition()) != null ? triValue(gSpin.getSelectedItemPosition()) : inst.effectiveCompatGlycin(this),
                    triValue(sSpin.getSelectedItemPosition()) != null ? triValue(sSpin.getSelectedItemPosition()) : inst.effectiveCompatSandbox(this),
                    argsEt.getText().toString().trim(), envEt.getText().toString());
                new AlertDialog.Builder(this)
                    .setTitle("启动脚本预览")
                    .setMessage(preview)
                    .setPositiveButton("确定", null)
                    .show();
            })
            .setNegativeButton("取消", null)
            .show();
    }

    private void showAddCustomAppDialog(Instance.CustomApp edit) {
        Instance inst = InstanceStore.find(this, instanceId);
        if (inst == null) return;
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(12), dp(20), dp(4));

        box.addView(fieldLabel("显示名称"));
        EditText nameEt = new EditText(this);
        nameEt.setSingleLine(true);
        nameEt.setHint("例如 Kitty / Zed / VS Code");
        if (edit != null) nameEt.setText(edit.name);
        box.addView(nameEt);

        box.addView(fieldLabel("启动命令"));
        EditText execEt = new EditText(this);
        execEt.setSingleLine(true);
        execEt.setHint("例如 kitty 或 code");
        if (edit != null) execEt.setText(edit.exec);
        box.addView(execEt);

        CheckBox termCb = new CheckBox(this);
        termCb.setText("在内置终端中运行（适用于命令行工具）");
        if (edit != null) termCb.setChecked(edit.terminal);
        box.addView(termCb);

        new AlertDialog.Builder(this)
            .setTitle(edit == null ? "添加自定义应用" : "编辑自定义应用")
            .setView(box)
            .setPositiveButton("保存", (d, w) -> {
                String n = nameEt.getText().toString().trim();
                String e = execEt.getText().toString().trim();
                if (n.isEmpty() || e.isEmpty()) {
                    Toast.makeText(this, "请填写名称和命令", Toast.LENGTH_SHORT).show();
                    return;
                }
                Instance.CustomApp ca = edit != null ? edit : new Instance.CustomApp();
                if (edit == null) {
                    ca.key = "custom:" + InstanceStore.sanitizeId(n) + "-" + (System.currentTimeMillis() % 10000);
                    inst.customApps.add(ca);
                }
                ca.name = n;
                ca.exec = e;
                ca.terminal = termCb.isChecked();
                InstanceStore.save(this);
                AppCatalog.invalidate(inst.id);
                scanApps(true);
            })
            .setNegativeButton("取消", null)
            .show();
    }

    private void showInstanceSettings() {
        Instance inst = InstanceStore.find(this, instanceId);
        if (inst == null) return;
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(12), dp(20), dp(4));

        box.addView(fieldLabel("实例名称"));
        EditText nameEt = new EditText(this);
        nameEt.setSingleLine(true);
        nameEt.setText(inst.name);
        box.addView(nameEt);

        box.addView(fieldLabel("HTTP 代理（留空则跟随全局：" + (Distro.getProxy(this).isEmpty() ? "直连" : Distro.getProxy(this)) + "）"));
        EditText proxyEt = new EditText(this);
        proxyEt.setSingleLine(true);
        proxyEt.setHint("跟随全局");
        if (inst.proxy != null) proxyEt.setText(inst.proxy);
        box.addView(proxyEt);

        String globalLang = Distro.getLang(this);
        String globalLangLbl = globalLang.isEmpty() ? ("默认 " + DesktopLogic.DEFAULT_LANG) : globalLang;
        box.addView(fieldLabel("语言环境 LANG（留空则跟随全局：" + globalLangLbl + "）"));
        EditText langEt = new EditText(this);
        langEt.setSingleLine(true);
        langEt.setHint("例如 zh_CN.UTF-8（中文需安装 glibcLocales）");
        if (inst.lang != null) langEt.setText(inst.lang);
        box.addView(langEt);

        box.addView(fieldLabel("镜像源（此实例覆盖）"));
        List<String> mirrorIds = new ArrayList<>();
        List<String> mirrorLabels = new ArrayList<>();
        mirrorIds.add("");
        mirrorLabels.add("跟随全局（当前 " + Distro.activeMirror(this).name + "）");
        mirrorIds.add(MirrorLogic.MIRROR_MANUAL);
        mirrorLabels.add("手动维护（不覆盖容器内主源）");
        for (MirrorLogic.MirrorSpec ms : MirrorLogic.BUILTIN) {
            mirrorIds.add(ms.id);
            mirrorLabels.add(ms.name);
        }
        for (MirrorLogic.MirrorSpec ms : Distro.getCustomMirrors(this)) {
            mirrorIds.add(ms.id);
            mirrorLabels.add(ms.name + "（自定义）");
        }
        int mSel = 0;
        if (inst.mirrorId != null) {
            int idx = mirrorIds.indexOf(inst.mirrorId);
            if (idx >= 0) mSel = idx;
        }
        Spinner mirrorSpin = makeSpinner(mirrorLabels.toArray(new String[0]), mSel);
        box.addView(mirrorSpin);

        AlertDialog[] dlgRef = new AlertDialog[1];
        TextView cfgBtn = UiKit.text(this, "编辑 Nix 配置文件（文本）", 13.5f, p.accentText, UiKit.SANS_MED);
        cfgBtn.setBackground(UiKit.rippleRound(this, p.accentSoft, p.accentPressed, 12f));
        cfgBtn.setPadding(dp(14), dp(10), dp(14), dp(10));
        cfgBtn.setClickable(true);
        cfgBtn.setFocusable(true);
        cfgBtn.setOnClickListener(v -> {
            if (dlgRef[0] != null) dlgRef[0].dismiss();
            ConfigEditorActivity.open(this, inst.id, null);
        });
        LinearLayout.LayoutParams cblp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cblp.topMargin = dp(8);
        box.addView(cfgBtn, cblp);

        int injectedCount = inst.sshKeyIds.size();
        String sshBtnSub = injectedCount == 0 ? "未注入 · 点击从全局密钥库选择"
            : ("已注入 " + injectedCount + " 把密钥到 " + inst.effectiveHome() + "/.ssh/");
        TextView sshBtn = UiKit.text(this, "SSH 密钥注入\n" + sshBtnSub, 13f, p.accentText, UiKit.SANS_MED);
        sshBtn.setBackground(UiKit.rippleRound(this, p.accentSoft, p.accentPressed, 12f));
        sshBtn.setPadding(dp(14), dp(10), dp(14), dp(10));
        sshBtn.setClickable(true);
        sshBtn.setFocusable(true);
        sshBtn.setOnClickListener(v -> {
            if (dlgRef[0] != null) dlgRef[0].dismiss();
            showSshKeysDialog(inst);
        });
        LinearLayout.LayoutParams sklp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sklp.topMargin = dp(8);
        box.addView(sshBtn, sklp);

        if (new File(inst.rootfsDir(), "usr/bin/nix").exists()) {
            LinearLayout tplRow = new LinearLayout(this);
            tplRow.setOrientation(LinearLayout.HORIZONTAL);
            TextView applyTplBtn = UiKit.text(this, "应用安装模板", 13f, p.accentText, UiKit.SANS_MED);
            applyTplBtn.setGravity(Gravity.CENTER);
            applyTplBtn.setBackground(UiKit.rippleRound(this, p.accentSoft, p.accentPressed, 12f));
            applyTplBtn.setPadding(dp(12), dp(10), dp(12), dp(10));
            applyTplBtn.setClickable(true);
            applyTplBtn.setFocusable(true);
            applyTplBtn.setOnClickListener(v -> {
                if (dlgRef[0] != null) dlgRef[0].dismiss();
                showApplyTemplateDialog(inst);
            });
            TextView exportTplBtn = UiKit.text(this, "导出为模板", 13f, p.accentText, UiKit.SANS_MED);
            exportTplBtn.setGravity(Gravity.CENTER);
            exportTplBtn.setBackground(UiKit.rippleRound(this, p.accentSoft, p.accentPressed, 12f));
            exportTplBtn.setPadding(dp(12), dp(10), dp(12), dp(10));
            exportTplBtn.setClickable(true);
            exportTplBtn.setFocusable(true);
            exportTplBtn.setOnClickListener(v -> {
                if (dlgRef[0] != null) dlgRef[0].dismiss();
                showExportTemplateDialog(inst);
            });
            LinearLayout.LayoutParams t1 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            LinearLayout.LayoutParams t2 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            t2.setMarginStart(dp(8));
            tplRow.addView(applyTplBtn, t1);
            tplRow.addView(exportTplBtn, t2);
            LinearLayout.LayoutParams trlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            trlp.topMargin = dp(8);
            box.addView(tplRow, trlp);
        }

        box.addView(fieldLabel("绑定挂载（留空则跟随全局；填 # none 禁用全部挂载；每行 host:guest）"));
        EditText bindsEt = new EditText(this);
        bindsEt.setMinLines(2);
        bindsEt.setMaxLines(5);
        bindsEt.setHint("跟随全局");
        if (inst.binds != null) bindsEt.setText(inst.binds);
        box.addView(bindsEt);
        if (!Distro.hasAllFilesAccess(this) && Distro.usesExternalStorageBinds(this, inst)) {
            TextView permBtn = UiKit.text(this,
                "全部文件访问权限未开启（/mnt/sdcard 看不到文件）· 前往开启",
                12.5f, p.accentText, UiKit.SANS_MED);
            permBtn.setBackground(UiKit.rippleRound(this, p.accentSoft, p.accentPressed, 12f));
            permBtn.setPadding(dp(14), dp(10), dp(14), dp(10));
            permBtn.setClickable(true);
            permBtn.setFocusable(true);
            permBtn.setOnClickListener(v -> {
                if (dlgRef[0] != null) dlgRef[0].dismiss();
                openStoragePermissionSettings();
            });
            LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            plp.topMargin = dp(6);
            box.addView(permBtn, plp);
        }

        box.addView(fieldLabel("Vulkan ICD JSON（留空跟随全局/自动）"));
        EditText vkEt = new EditText(this);
        vkEt.setSingleLine(true);
        if (inst.vkIcd != null) vkEt.setText(inst.vkIcd);
        box.addView(vkEt);

        String instTurnip = Distro.turnipSummaryWithMeta(this, Distro.instanceTurnipFile(inst),
            Distro.turnipSlot(false, inst));
        String sharedTurnip = Distro.turnipSummaryWithMeta(this, Distro.sharedTurnipFile(this),
            Distro.turnipSlot(false, null));
        String turnipSub = !instTurnip.isEmpty() ? ("使用实例独享 · " + instTurnip)
            : (!sharedTurnip.isEmpty() ? ("继承全局共享 · " + sharedTurnip) : "未安装 · 在线下载或导入 Linux 版");
        TextView turnipBtn = UiKit.text(this, "客体 Turnip 驱动（此实例）\n" + turnipSub, 13f, p.accentText, UiKit.SANS_MED);
        turnipBtn.setBackground(UiKit.rippleRound(this, p.accentSoft, p.accentPressed, 12f));
        turnipBtn.setPadding(dp(14), dp(10), dp(14), dp(10));
        turnipBtn.setClickable(true);
        turnipBtn.setFocusable(true);
        turnipBtn.setOnClickListener(v -> {
            if (dlgRef[0] != null) dlgRef[0].dismiss();
            openInstanceTurnip(inst);
        });
        LinearLayout.LayoutParams tblp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tblp.topMargin = dp(8);
        box.addView(turnipBtn, tblp);

        box.addView(fieldLabel("默认显示缩放（可被单个应用覆盖）"));
        int sysS120 = WaylandServer.scale120FromDensity(getResources().getDisplayMetrics().density);
        int[] scaleVals = buildScaleValues(inst.scale120);
        Spinner scaleSpin = scaleSpinner(scaleVals, inst.scale120,
            "跟随系统（当前 " + DesktopLogic.formatScale(sysS120) + "）");
        box.addView(scaleSpin);
        TextView scalePreview = UiKit.text(this, "", 12f, p.textTertiary, UiKit.SANS);
        scalePreview.setPadding(dp(2), dp(2), dp(2), dp(4));
        box.addView(scalePreview);
        Runnable updateInstPreview = () -> {
            int sel = scaleVals[scaleSpin.getSelectedItemPosition()];
            int[] wh = physicalScreenSize();
            scalePreview.setText(DesktopLogic.formatLogicalPreview(wh[0], wh[1], sel > 0 ? sel : sysS120, ""));
        };
        scaleSpin.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View v, int pos, long id) { updateInstPreview.run(); }
            @Override public void onNothingSelected(AdapterView<?> parent) {}
        });
        updateInstPreview.run();

        box.addView(fieldLabel("启用 Zink"));
        Spinner zSpin = triSpinner(inst.zink, Distro.isZinkEnabled(this));
        box.addView(zSpin);

        box.addView(fieldLabel("禁用 Glycin 图片沙盒"));
        Spinner gSpin = triSpinner(inst.compatGlycin, Distro.isCompatGlycin(this));
        box.addView(gSpin);

        box.addView(fieldLabel("禁用浏览器 / Electron 内置沙盒"));
        Spinner sSpin = triSpinner(inst.compatSandbox, Distro.isCompatSandbox(this));
        box.addView(sSpin);

        boolean running = LinuxService.isRunning(inst.id);
        String initUser = inst.effectiveUsername();
        box.addView(fieldLabel(running ? "运行用户（关机后可修改）" : "运行用户（留空或 root 则以 fake-root 运行）"));
        EditText userEt = new EditText(this);
        userEt.setSingleLine(true);
        userEt.setHint(DesktopLogic.DEFAULT_USERNAME);
        userEt.setText(initUser);
        userEt.setEnabled(!running);
        box.addView(userEt);

        ScrollView sv = new ScrollView(this);
        sv.addView(box);
        dlgRef[0] = new AlertDialog.Builder(this)
            .setTitle("实例设置")
            .setView(sv)
            .setPositiveButton("保存", (d, w) -> {
                String n = nameEt.getText().toString().trim();
                if (!n.isEmpty()) inst.name = n;
                String pr = proxyEt.getText().toString().trim();
                inst.proxy = pr.isEmpty() ? null : pr;
                String lgRaw = langEt.getText().toString().trim();
                String lg = DesktopLogic.sanitizeLang(lgRaw);
                boolean langInvalid = !lgRaw.isEmpty() && lg.isEmpty();
                if (!langInvalid) inst.lang = lg.isEmpty() ? null : lg;
                String selMirror = mirrorIds.get(mirrorSpin.getSelectedItemPosition());
                inst.mirrorId = selMirror.isEmpty() ? null : selMirror;
                String bd = bindsEt.getText().toString();
                inst.binds = bd.trim().isEmpty() ? null : bd;
                String vk = vkEt.getText().toString().trim();
                inst.vkIcd = vk.isEmpty() ? null : vk;
                inst.scale120 = scaleVals[scaleSpin.getSelectedItemPosition()];
                inst.zink = triValue(zSpin.getSelectedItemPosition());
                inst.compatGlycin = triValue(gSpin.getSelectedItemPosition());
                inst.compatSandbox = triValue(sSpin.getSelectedItemPosition());
                String userRaw = userEt.getText().toString().trim();
                String user = DesktopLogic.sanitizeUsername(userRaw);
                String oldUser = inst.effectiveUsername();
                String oldHomePath = inst.effectiveHome();
                String userErr = null;
                boolean userChanged = false;
                if (LinuxService.isRunning(inst.id)) {
                    if (!userRaw.equals(initUser)) userErr = "实例正在运行，请关机后再修改用户";
                } else if (!userRaw.isEmpty() && !"root".equals(userRaw) && user.isEmpty()) {
                    userErr = "用户名格式无效或为系统保留名，已保留原值";
                } else if (!user.isEmpty() && !user.equals(oldUser)
                        && !Distro.syncGuestUser(inst.rootfsDir(), user, inst.shell, false)) {
                    userErr = "用户名与系统内置账号冲突，已保留原值";
                } else if (!user.equals(oldUser) || ("root".equals(userRaw) && !inst.fakeRoot)) {
                    if (!oldUser.isEmpty() && !user.isEmpty()) {
                        File oldHome = new File(inst.rootfsDir(), "home/" + oldUser);
                        File newHome = new File(inst.rootfsDir(), "home/" + user);
                        if (oldHome.isDirectory() && !newHome.exists()) oldHome.renameTo(newHome);
                    }
                    inst.username = user;
                    inst.fakeRoot = user.isEmpty();
                    userChanged = true;
                }
                InstanceStore.save(this);
                Distro.syncRuntimeConfig(this, inst);
                if (userChanged) {
                    if (!oldHomePath.equals(inst.effectiveHome())) {
                        try { SshKeyStore.cleanupManagedKeysInHome(inst.rootfsDir(), oldHomePath); } catch (IOException ignored) {}
                    }
                    if (!inst.sshKeyIds.isEmpty()) {
                        try { SshKeyStore.syncInstanceSshKeys(this, inst); } catch (IOException ignored) {}
                    }
                    AppCatalog.invalidate(inst.id);
                    scanApps(true);
                }
                WaylandServer.refreshAppOverrides(inst);
                refreshHero();

                if (userErr != null) {
                    Toast.makeText(this, "已保存（" + userErr + "）", Toast.LENGTH_LONG).show();
                } else if (langInvalid) {
                    Toast.makeText(this, "已保存（语言环境格式无效，已保留原值）", Toast.LENGTH_LONG).show();
                } else {
                    Toast.makeText(this, "已保存（挂载与语言变更需重启/重开会话生效）", Toast.LENGTH_SHORT).show();
                }
            })
            .setNegativeButton("取消", null)
            .show();
    }

    private void installRuntimeBase(Instance inst) {
        runProgress("正在更新图形底座", l -> Distro.installRuntimeBase(getApplicationContext(), inst, l), () -> {
            AppCatalog.invalidate(inst.id);
            iconMap.clear();
            refreshHero();
            scanApps(true);
            Toast.makeText(this, "图形底座已更新（若实例正在运行，重启后生效）", Toast.LENGTH_SHORT).show();
        });
    }

    private void showSshKeysDialog(Instance inst) {
        List<SshKeyStore.SshKeyMeta> allKeys = SshKeyStore.list(this);
        List<String> draft = new ArrayList<>();
        for (String kid : inst.sshKeyIds) {
            for (SshKeyStore.SshKeyMeta k : allKeys) {
                if (k.id.equals(kid) && !draft.contains(kid)) {
                    draft.add(kid);
                    break;
                }
            }
        }

        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);

        TextView intro = UiKit.text(this,
            "选中的密钥将写入 " + inst.effectiveHome() + "/.ssh/（0600），并自动维护 ~/.ssh/config 托管块（保留自定义配置）。",
            12.5f, p.textSecondary, UiKit.SANS);
        intro.setPadding(dp(2), 0, dp(2), dp(10));
        body.addView(intro);

        UiKit.StyledDialog[] dlgRef = new UiKit.StyledDialog[1];
        boolean hasSsh = Distro.hasOpensshClient(inst);
        if (!hasSsh) {
            LinearLayout sshWarn = new LinearLayout(this);
            sshWarn.setOrientation(LinearLayout.VERTICAL);
            sshWarn.setBackground(UiKit.roundRect(this, p.bg, 14f));
            sshWarn.setPadding(dp(12), dp(10), dp(12), dp(10));
            sshWarn.addView(UiKit.text(this, "当前实例未安装 OpenSSH 客户端（老实例未预装 ssh 命令）。",
                12.5f, p.textPrimary, UiKit.SANS_MED));
            LinearLayout installBtn = UiKit.tonalButton(this, "一键补装 openssh-client-default",
                R.drawable.ic_download, p.accentSoft, p.accentText, p.accentPressed);
            installBtn.setMinimumHeight(dp(34));
            installBtn.setPadding(dp(12), dp(6), dp(14), dp(6));
            installBtn.setOnClickListener(v -> {
                if (dlgRef[0] != null) dlgRef[0].dismiss();
                installOpensshClient(inst, () -> showSshKeysDialog(inst));
            });
            sshWarn.addView(installBtn, UiKit.lpWrap(this, 0, 8, 0, 0));
            body.addView(sshWarn, UiKit.lpMatchWrap(this, 0, 10));
        }

        LinearLayout listHost = new LinearLayout(this);
        listHost.setOrientation(LinearLayout.VERTICAL);
        body.addView(listHost, UiKit.lpMatchWrap(this, 0, 0));

        TextView warnTv = UiKit.text(this, "", 12f, p.danger, UiKit.SANS);
        warnTv.setPadding(dp(2), dp(8), dp(2), 0);
        warnTv.setVisibility(View.GONE);
        body.addView(warnTv);

        TextView riskTv = UiKit.text(this,
            "提示：所选包含无口令密钥，请勿注入不信任或禁用浏览器沙盒的实例。",
            11.5f, p.textTertiary, UiKit.SANS);
        riskTv.setPadding(dp(2), dp(6), dp(2), 0);
        riskTv.setVisibility(View.GONE);
        body.addView(riskTv);

        Runnable[] renderRows = new Runnable[1];
        renderRows[0] = () -> {
            listHost.removeAllViews();
            if (allKeys.isEmpty()) {
                LinearLayout emptyBox = new LinearLayout(this);
                emptyBox.setOrientation(LinearLayout.VERTICAL);
                emptyBox.setBackground(UiKit.roundRect(this, p.bg, 14f));
                emptyBox.setPadding(dp(14), dp(14), dp(14), dp(14));
                emptyBox.addView(UiKit.text(this, "全局 SSH 密钥库为空，请先新建或导入密钥。",
                    13f, p.textSecondary, UiKit.SANS));
                LinearLayout goManage = UiKit.tonalButton(this, "前往管理 SSH 密钥", R.drawable.ic_key,
                    p.accentSoft, p.accentText, p.accentPressed);
                goManage.setOnClickListener(v -> {
                    if (dlgRef[0] != null) dlgRef[0].dismiss();
                    startActivity(new Intent(this, SshKeysActivity.class));
                });
                emptyBox.addView(goManage, UiKit.lpWrap(this, 0, 10, 0, 0));
                listHost.addView(emptyBox, UiKit.lpMatchWrap(this, 0, 0));
                warnTv.setVisibility(View.GONE);
                riskTv.setVisibility(View.GONE);
                return;
            }

            LinearLayout card = new LinearLayout(this);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setBackground(UiKit.roundRectStroke(this, p.bg, p.stroke, 1f, 14f));
            UiKit.clipRounded(card, dp(14));
            List<SshKeyLogic.ManagedEntry> selectedManaged = new ArrayList<>();
            boolean hasUnenc = false;
            for (int i = 0; i < allKeys.size(); i++) {
                SshKeyStore.SshKeyMeta k = allKeys.get(i);
                boolean sel = draft.contains(k.id);
                if (sel) {
                    selectedManaged.add(new SshKeyLogic.ManagedEntry(k.id, k.hostPattern));
                    if (!k.encrypted) hasUnenc = true;
                }
                if (i > 0) card.addView(UiKit.hairline(this, p, 14));
                String sub = SshKeyLogic.algorithmBadge(k.algorithm)
                    + (k.encrypted ? " · 已加密" : " · 无口令")
                    + " · Host " + k.hostPattern;
                card.addView(UiKit.optionRow(this, p, k.name, sub, sel, () -> {
                    if (draft.contains(k.id)) draft.remove(k.id);
                    else draft.add(k.id);
                    renderRows[0].run();
                }));
            }
            listHost.addView(card, UiKit.lpMatchWrap(this, 0, 0));

            int wc = SshKeyLogic.countWildcardKeys(selectedManaged);
            if (wc > SshKeyLogic.WILDCARD_KEY_WARN_THRESHOLD) {
                warnTv.setText("已选 " + wc + " 把匹配 Host * 的密钥，超过 OpenSSH 默认 MaxAuthTries 6 可能导致认证失败；建议为部分密钥指定具体 Host。");
                warnTv.setVisibility(View.VISIBLE);
            } else {
                warnTv.setVisibility(View.GONE);
            }
            riskTv.setVisibility(hasUnenc ? View.VISIBLE : View.GONE);
        };
        renderRows[0].run();

        if (!allKeys.isEmpty()) {
            LinearLayout manageLink = UiKit.tonalButton(this, "管理全局 SSH 密钥库", R.drawable.ic_key,
                p.surfaceMuted, p.textSecondary, p.surfacePressed);
            manageLink.setMinimumHeight(dp(34));
            manageLink.setPadding(dp(12), dp(6), dp(14), dp(6));
            manageLink.setOnClickListener(v -> {
                if (dlgRef[0] != null) dlgRef[0].dismiss();
                startActivity(new Intent(this, SshKeysActivity.class));
            });
            body.addView(manageLink, UiKit.lpWrap(this, 0, 10, 0, 0));
        }

        ScrollView sv = UiKit.cappedScrollView(this, 0.65f);
        sv.addView(body);
        UiKit.StyledDialog sd = UiKit.styledDialog(this, p, "SSH 密钥注入", sv);
        dlgRef[0] = sd;
        sd.addAction("取消", p.surfaceMuted, p.textSecondary, p.surfacePressed, sd::dismiss);
        if (!allKeys.isEmpty() || !inst.sshKeyIds.isEmpty()) {
            sd.addAction("保存并同步", p.accentSoft, p.accentText, p.accentPressed, () -> {
                List<String> prevIds = new ArrayList<>(inst.sshKeyIds);
                inst.sshKeyIds.clear();
                inst.sshKeyIds.addAll(draft);
                try {
                    SshKeyStore.syncInstanceSshKeys(this, inst);
                    InstanceStore.save(this);
                    sd.dismiss();
                    Toast.makeText(this,
                        draft.isEmpty()
                            ? ("已清理 " + inst.effectiveHome() + "/.ssh/ 中的 Oronix 托管密钥")
                            : ("已同步 " + draft.size() + " 把 SSH 密钥到 " + inst.effectiveHome() + "/.ssh/"),
                        Toast.LENGTH_SHORT).show();
                    if (!draft.isEmpty() && !Distro.hasOpensshClient(inst)) {
                        UiKit.styledConfirmDialog(this, p, "未检测到 SSH 客户端",
                            "密钥已同步完成，但当前实例未安装 openssh-client-default，无法直接运行 ssh。是否立即补装？",
                            "立即补装", false, () -> installOpensshClient(inst, null));
                    }
                } catch (IOException e) {
                    inst.sshKeyIds.clear();
                    inst.sshKeyIds.addAll(prevIds);
                    Toast.makeText(this, "同步 SSH 密钥失败：" + e.getMessage(), Toast.LENGTH_LONG).show();
                }
            });
        }
        sd.show();
    }

    private void installOpensshClient(Instance inst, Runnable onDone) {
        UiKit.ProgressDialog pd = UiKit.styledProgressDialog(this, p, "正在补装 OpenSSH 客户端",
            "正在运行 apk add openssh-client-default...", null);
        Thread t = new Thread(() -> {
            try {
                Distro.ensureOpensshClient(getApplicationContext(), inst, line -> runOnUiThread(() -> {
                    if (!isFinishing() && !isDestroyed() && pd.isShowing() && line != null && !line.trim().isEmpty()) {
                        pd.update(line.trim(), 0);
                    }
                }));
                runOnUiThread(() -> {
                    pd.dismiss();
                    if (isFinishing() || isDestroyed()) return;
                    Toast.makeText(this, "已安装 OpenSSH 客户端（ssh）", Toast.LENGTH_SHORT).show();
                    if (onDone != null) onDone.run();
                });
            } catch (Throwable e) {
                String msg = e.getMessage() != null ? e.getMessage() : e.toString();
                runOnUiThread(() -> {
                    pd.dismiss();
                    if (!isFinishing() && !isDestroyed()) {
                        UiKit.styledConfirmDialog(this, p, "补装 OpenSSH 失败", msg, "确定", false, null);
                    }
                });
            }
        }, "InstallOpenssh");
        t.setDaemon(true);
        t.start();
    }

    private void confirmReset(Instance inst) {
        new AlertDialog.Builder(this)
            .setTitle("重置 " + inst.name + "？")
            .setMessage("这将清空该实例的 rootfs、profile 与 GC root 并重新初始化，共享 /nix 中的缓存可复用。")
            .setPositiveButton("重置", (d, w) -> {
                LinuxService.stopInstance(this, inst.id);
                runProgress("正在重置实例", l -> {
                    waitStopped(inst.id);
                    Distro.reinstallInstance(getApplicationContext(), inst, l);
                }, () -> {
                    AppCatalog.invalidate(inst.id);
                    iconMap.clear();
                    refreshHero();
                    scanApps(true);
                });
            })
            .setNegativeButton("取消", null)
            .show();
    }

    private void confirmDelete(Instance inst) {
        new AlertDialog.Builder(this)
            .setTitle("删除 " + inst.name + "？")
            .setMessage("这将永久删除该实例的 rootfs 及专属 GC root，不会影响其他实例；释放共享 /nix 空间请在设置中执行垃圾回收。")
            .setPositiveButton("删除", (d, w) -> {
                LinuxService.stopInstance(this, inst.id);
                runProgress("正在删除实例", l -> {
                    l.onStage("正在停止并删除文件...", 30);
                    waitStopped(inst.id);
                    Distro.removeInstanceNixRoots(getApplicationContext(), inst.id);
                    Distro.deleteRecursive(inst.rootfsDir());
                    InstanceStore.remove(getApplicationContext(), inst.id);
                    AppCatalog.invalidate(inst.id);
                    l.onStage("已删除", 100);
                }, this::finish);
            })
            .setNegativeButton("取消", null)
            .show();
    }

    private static void waitStopped(String instId) {
        for (int i = 0; i < 30 && LinuxService.isRunning(instId); i++) {
            try { Thread.sleep(100); } catch (InterruptedException ignored) { break; }
        }
    }

    private interface TaskBody { void run(Distro.InstallListener l) throws Exception; }

    private void runProgress(String title, TaskBody body, Runnable onDone) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(22), dp(14), dp(22), dp(6));
        TextView msg = UiKit.text(this, "准备中...", 13.5f, p.textSecondary, UiKit.SANS);
        box.addView(msg);
        ProgressBar pb = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        pb.setMax(100);
        pb.setIndeterminate(true);
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        plp.topMargin = dp(12);
        box.addView(pb, plp);
        AlertDialog dlg = new AlertDialog.Builder(this).setTitle(title).setView(box).setCancelable(false).create();
        dlg.show();
        new Thread(() -> {
            try {
                body.run((t, pct) -> runOnUiThread(() -> {
                    msg.setText(t);
                    pb.setIndeterminate(pct <= 0);
                    if (pct > 0) pb.setProgress(Math.min(100, pct));
                }));
                runOnUiThread(() -> { if (dlg.isShowing()) dlg.dismiss(); onDone.run(); });
            } catch (Throwable t) {
                runOnUiThread(() -> {
                    if (dlg.isShowing()) dlg.dismiss();
                    new AlertDialog.Builder(this).setTitle("失败")
                        .setMessage(t.getMessage()).setPositiveButton("确定", null).show();
                });
            }
        }, "InstOp").start();
    }

    private void showApplyTemplateDialog(Instance inst) {
        List<TemplateLogic.TemplateSpec> all = TemplateStore.listAll(this);
        LinearLayout card = UiKit.groupedCard(this, p);
        card.setBackground(UiKit.roundRect(this, p.bg, 14f));
        final UiKit.StyledDialog[] dlgRef = { null };
        for (int i = 0; i < all.size(); i++) {
            if (i > 0) card.addView(UiKit.hairline(this, p, 16));
            TemplateLogic.TemplateSpec spec = all.get(i);
            String title = spec.name + (spec.builtin ? "" : (spec.isRemote() ? "（远程）" : "（本地）"));
            String sub = TemplatesActivity.formatPackageSummary(spec)
                + (!spec.description.isEmpty() ? ("\n" + spec.description) : "");
            card.addView(UiKit.settingsRow(this, p, title, sub, UiKit.chevron(this, p), v -> {
                if (dlgRef[0] != null) dlgRef[0].dismiss();
                TemplateApplyHelper.applyWithResult(this, p, inst, spec, false, applied -> {
                    if (!applied) return;
                    AppCatalog.invalidate(inst.id);
                    iconMap.clear();
                    refreshHero();
                    scanApps(true);
                });
            }));
        }
        ScrollView sv = UiKit.cappedScrollView(this, 0.56f);
        sv.addView(card);
        UiKit.StyledDialog sd = UiKit.styledDialog(this, p, "应用安装模板", sv);
        dlgRef[0] = sd;
        sd.addAction("管理模板", p.surfaceMuted, p.accentText, p.surfacePressed, () -> {
            sd.dismiss();
            startActivity(new Intent(this, TemplatesActivity.class));
        });
        sd.addAction("取消", p.surfaceMuted, p.textSecondary, p.surfacePressed, sd::dismiss);
        sd.show();
    }

    private void showExportTemplateDialog(Instance inst) {
        UiKit.ProgressDialog pd = UiKit.styledProgressDialog(this, p, "正在扫描实例软件包",
            "读取已安装的声明式包与配置...", null);
        Thread t = new Thread(() -> {
            TemplateLogic.ExportReport report = TemplateStore.exportInstanceToSpec(
                getApplicationContext(), inst, inst.name + " 模板", "", "");
            runOnUiThread(() -> {
                pd.dismiss();
                if (isFinishing() || isDestroyed()) return;
                showExportTemplateConfirmDialog(inst, report);
            });
        }, "ExportInstanceTemplate");
        t.setDaemon(true);
        t.start();
    }

    private void showExportTemplateConfirmDialog(Instance inst, TemplateLogic.ExportReport report) {
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);

        StringBuilder summary = new StringBuilder();
        summary.append("纳入 ").append(report.exportedPkgCount).append(" 个声明式软件包");
        if (!report.template.sources.isEmpty()) {
            summary.append(" · ").append(report.template.sources.size()).append(" 个自定义源");
        }
        if (!report.template.extraCaches.isEmpty()) {
            summary.append(" · ").append(report.template.extraCaches.size()).append(" 个额外缓存");
        }
        String cfg = TemplateApplyHelper.describePortableSettings(report.template);
        if (!cfg.isEmpty()) summary.append("\n便携配置：").append(cfg);
        summary.append("\n已自动脱敏：本机代理、镜像站、绑定挂载、Vulkan ICD 与实例路径不会写入模板。");
        TextView sumTv = UiKit.text(this, summary.toString(), 12.5f, p.textSecondary, UiKit.SANS);
        sumTv.setLineSpacing(dp(2), 1f);
        body.addView(sumTv);

        if (!report.skippedItems.isEmpty()) {
            StringBuilder sk = new StringBuilder("跳过 ").append(report.skippedItems.size()).append(" 项不可移植/非托管包：");
            for (String s : report.skippedItems) sk.append("\n• ").append(s);
            TextView skTv = UiKit.text(this, sk.toString(), 12f, p.danger, UiKit.SANS);
            skTv.setBackground(UiKit.roundRect(this, p.dangerSoft, 10f));
            skTv.setPadding(dp(10), dp(8), dp(10), dp(8));
            body.addView(skTv, UiKit.lpMatchWrap(this, 8, 0));
        }

        UiKit.InputField nameField = UiKit.inputField(this, p, "模板名称", "输入模板名称",
            report.template.name, false);
        body.addView(nameField.root, UiKit.lpMatchWrap(this, 10, 8));

        UiKit.InputField descField = UiKit.inputField(this, p, "描述（可选）", "例如：我的主力开发环境",
            report.template.description, false);
        body.addView(descField.root, UiKit.lpMatchWrap(this, 0, 12));

        LinearLayout destCard = UiKit.groupedCard(this, p);
        destCard.setBackground(UiKit.roundRect(this, p.bg, 14f));
        final UiKit.StyledDialog[] dlgRef = { null };

        Runnable prepareSpec = () -> {
            String nm = nameField.getTrimmed();
            if (!nm.isEmpty()) report.template.name = nm;
            report.template.description = descField.getTrimmed();
            report.template.updatedAtMs = System.currentTimeMillis();
        };

        destCard.addView(UiKit.settingsRow(this, p, "保存到本地模板库",
            "保存后可在新建实例与「设置 → 安装模板」中直接使用",
            UiKit.chevron(this, p), v -> {
                if (nameField.getTrimmed().isEmpty()) { nameField.setError("请输入模板名称"); return; }
                prepareSpec.run();
                try {
                    report.template.id = TemplateStore.uniqueId(this, report.template.name);
                    TemplateStore.save(this, report.template);
                    if (dlgRef[0] != null) dlgRef[0].dismiss();
                    Toast.makeText(this, "已保存到本地模板库「" + report.template.name + "」", Toast.LENGTH_LONG).show();
                } catch (Throwable t) {
                    Toast.makeText(this, "保存失败：" + t.getMessage(), Toast.LENGTH_LONG).show();
                }
            }));
        destCard.addView(UiKit.hairline(this, p, 16));
        destCard.addView(UiKit.settingsRow(this, p, "导出为 JSON 文件 (SAF)",
            "通过系统文件选择器保存到本机或云盘目录",
            UiKit.chevron(this, p), v -> {
                if (nameField.getTrimmed().isEmpty()) { nameField.setError("请输入模板名称"); return; }
                prepareSpec.run();
                if (dlgRef[0] != null) dlgRef[0].dismiss();
                exportTemplateToSaf(report.template);
            }));
        destCard.addView(UiKit.hairline(this, p, 16));
        destCard.addView(UiKit.settingsRow(this, p, "写入当前实例 ~/.config/oronix/template.json",
            "导出到 " + inst.effectiveHome() + "/.config/oronix/template.json（方便终端 git 提交）",
            UiKit.chevron(this, p), v -> {
                if (nameField.getTrimmed().isEmpty()) { nameField.setError("请输入模板名称"); return; }
                prepareSpec.run();
                try {
                    String path = TemplateStore.writeSnapshotToInstance(inst, report.template);
                    if (dlgRef[0] != null) dlgRef[0].dismiss();
                    UiKit.styledConfirmDialog(this, p, "已写入实例",
                        "已导出到：\n" + path + "\n\n可在终端进入对应目录执行 git diff / git commit && git push。",
                        "确定", false, null);
                } catch (Throwable t) {
                    UiKit.styledConfirmDialog(this, p, "写入失败", t.getMessage(), "确定", false, null);
                }
            }));
        body.addView(destCard, UiKit.lpMatchWrap(this, 0, 0));

        ScrollView sv = UiKit.cappedScrollView(this, 0.62f);
        sv.addView(body);
        UiKit.StyledDialog sd = UiKit.styledDialog(this, p, "导出为安装模板", sv);
        dlgRef[0] = sd;
        sd.addAction("取消", p.surfaceMuted, p.textSecondary, p.surfacePressed, sd::dismiss);
        sd.show();
    }

    @SuppressWarnings("deprecation")
    private void exportTemplateToSaf(TemplateLogic.TemplateSpec spec) {
        pendingExportTemplate = spec;
        Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("application/json");
        String safe = TemplateLogic.safeTemplateId(spec.name);
        if (safe.isEmpty()) safe = "oronix-template";
        i.putExtra(Intent.EXTRA_TITLE, safe + ".oronix-template.json");
        try {
            startActivityForResult(i, REQ_EXPORT_TEMPLATE);
        } catch (Throwable t) {
            pendingExportTemplate = null;
            Toast.makeText(this, "无法打开文件选择器", Toast.LENGTH_SHORT).show();
        }
    }

    @SuppressWarnings("deprecation")
    private void openInstanceTurnip(Instance inst) {
        startActivityForResult(TurnipActivity.intent(this, false, inst.id), REQ_IMPORT_TURNIP);
    }

    @SuppressWarnings("deprecation")
    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == REQ_EXPORT_TEMPLATE) {
            TemplateLogic.TemplateSpec spec = pendingExportTemplate;
            pendingExportTemplate = null;
            if (res == RESULT_OK && data != null && data.getData() != null && spec != null) {
                try (OutputStream os = getContentResolver().openOutputStream(data.getData())) {
                    if (os == null) throw new IOException("无法写入目标文件");
                    os.write(TemplateLogic.serializeTemplateJson(spec, false).getBytes(StandardCharsets.UTF_8));
                    Toast.makeText(this, "已导出模板「" + spec.name + "」", Toast.LENGTH_SHORT).show();
                } catch (Throwable t) {
                    UiKit.styledConfirmDialog(this, p, "导出失败", t.getMessage(), "确定", false, null);
                }
            }
            return;
        }
        if (req != REQ_IMPORT_TURNIP || res != RESULT_OK) return;
        Instance inst = InstanceStore.find(this, instanceId);
        if (inst == null) return;
        new AlertDialog.Builder(this)
            .setTitle("客体 Turnip 已变更")
            .setMessage("已同步到实例 flake 目录。是否立即重建图形底座以生效？")
            .setPositiveButton("立即重建图形底座", (d, w) -> installRuntimeBase(inst))
            .setNegativeButton("稍后", (d, w) -> refreshHero())
            .show();
    }

    private void openStoragePermissionSettings() {
        pendingStorageCheck = !Distro.hasAllFilesAccess(this);
        Distro.openAllFilesAccessSettings(this, REQ_STORAGE);
    }

    @Override
    public void onRequestPermissionsResult(int req, String[] perms, int[] grants) {
        super.onRequestPermissionsResult(req, perms, grants);
        if (req == REQ_STORAGE) {
            if (pendingStorageCheck) {
                pendingStorageCheck = false;
                if (Distro.hasAllFilesAccess(this)) {
                    Toast.makeText(this, "已开启存储访问权限", Toast.LENGTH_SHORT).show();
                } else {
                    Toast.makeText(this, "未授予存储权限，可在系统应用设置中手动开启", Toast.LENGTH_LONG).show();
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

    private TextView fieldLabel(String text) {
        TextView tv = UiKit.text(this, text, 12.5f, p.textSecondary, UiKit.SANS_MED);
        tv.setPadding(0, dp(12), 0, dp(2));
        return tv;
    }

    private static int[] buildScaleValues(int cur) {
        int[] base = DesktopLogic.SCALE_PRESETS_120;
        boolean extra = cur > 0;
        if (extra) {
            for (int v : base) { if (v == cur) { extra = false; break; } }
        }
        int[] out = new int[1 + base.length + (extra ? 1 : 0)];
        out[0] = 0;
        System.arraycopy(base, 0, out, 1, base.length);
        if (extra) out[out.length - 1] = cur;
        return out;
    }

    private Spinner scaleSpinner(int[] values, int cur, String inheritLabel) {
        String[] opts = new String[values.length];
        int sel = 0;
        for (int i = 0; i < values.length; i++) {
            opts[i] = values[i] == 0 ? inheritLabel : DesktopLogic.formatScale(values[i]);
            if (values[i] == cur) sel = i;
        }
        return makeSpinner(opts, sel);
    }

    private Spinner orientationSpinner(String cur) {
        String[] opts = { "跟随系统", "横屏（自动旋转）", "竖屏（自动旋转）" };
        int sel = DesktopLogic.ORIENT_LANDSCAPE.equals(cur) ? 1
            : (DesktopLogic.ORIENT_PORTRAIT.equals(cur) ? 2 : 0);
        return makeSpinner(opts, sel);
    }

    private static String orientationValue(int pos) {
        if (pos == 1) return DesktopLogic.ORIENT_LANDSCAPE;
        if (pos == 2) return DesktopLogic.ORIENT_PORTRAIT;
        return "";
    }

    private Spinner imeModeSpinner(String cur) {
        String[] opts = {
            "跟随全局（当前" + Distro.imeModeLabel(Distro.getImeMode(this)) + "）",
            "压缩窗口（避让软键盘）",
            "悬浮覆盖（不压缩画面）"
        };
        int sel = DesktopLogic.IME_MODE_RESIZE.equals(cur) ? 1
            : (DesktopLogic.IME_MODE_OVERLAY.equals(cur) ? 2 : 0);
        return makeSpinner(opts, sel);
    }

    private static String imeModeValue(int pos) {
        if (pos == 1) return DesktopLogic.IME_MODE_RESIZE;
        if (pos == 2) return DesktopLogic.IME_MODE_OVERLAY;
        return "";
    }

    private Spinner autoImeSpinner(boolean disableAutoIme) {
        String[] opts = { "开启（跟随应用输入焦点，默认）", "关闭（仅手动点击悬浮键盘按钮）" };
        return makeSpinner(opts, disableAutoIme ? 1 : 0);
    }

    private static final String[] BACK_MODE_KEYS = {
        "", DesktopLogic.BACK_MODE_ESC, DesktopLogic.BACK_MODE_NAV_BACK,
        DesktopLogic.BACK_MODE_BACKGROUND, DesktopLogic.BACK_MODE_DOUBLE_CLOSE, DesktopLogic.BACK_MODE_IGNORE
    };

    private Spinner backModeSpinner(String cur) {
        String[] opts = {
            "跟随全局（当前" + Distro.backModeLabel(Distro.getBackMode(this)) + "）",
            "发送 Esc（取消 / 退出浮层）",
            "页面后退（XF86Back）",
            "退回后台（保留窗口运行）",
            "双击关闭窗口",
            "仅关菜单 / 忽略（防误触）"
        };
        int sel = 0;
        for (int i = 1; i < BACK_MODE_KEYS.length; i++) {
            if (BACK_MODE_KEYS[i].equals(cur)) { sel = i; break; }
        }
        return makeSpinner(opts, sel);
    }

    private static String backModeValue(int pos) {
        return (pos >= 0 && pos < BACK_MODE_KEYS.length) ? BACK_MODE_KEYS[pos] : "";
    }

    private static final String[] RECIPE_KEYS = {
        "", DesktopLogic.RECIPE_KEY_NONE, DesktopLogic.RECIPE_KEY_ELECTRON,
        DesktopLogic.RECIPE_KEY_FIREFOX, DesktopLogic.RECIPE_KEY_ZED, DesktopLogic.RECIPE_KEY_X11
    };

    private static String recipeShortName(int recipe) {
        if (recipe == DesktopLogic.RECIPE_ELECTRON) return "Electron";
        if (recipe == DesktopLogic.RECIPE_FIREFOX) return "Firefox";
        if (recipe == DesktopLogic.RECIPE_ZED) return "Zed";
        if (recipe == DesktopLogic.RECIPE_X11) return "X11";
        return "无";
    }

    private static String recipeDescription(AppCatalog.LinuxApp app, String overrideKey) {
        boolean manual = overrideKey != null && !overrideKey.isEmpty();
        int r = DesktopLogic.resolveRecipe(app.recipe, overrideKey);
        if (r == DesktopLogic.RECIPE_NONE) {
            return (manual ? "已禁用配方，仅运行原始命令：" : "原始命令：") + app.execClean;
        }
        String src = manual ? "已手动指定配方" : (app.recipeAutoDetected ? "已自动探测配方" : "已匹配内置配方");
        if (r == DesktopLogic.RECIPE_FIREFOX) {
            return src + "：Firefox（Wayland 与 Zink 硬件 WebRender；开启沙盒兼容时关闭 MOZ 内置沙盒）";
        }
        if (r == DesktopLogic.RECIPE_ELECTRON) {
            return src + (DesktopLogic.isPaseoApp(app.execBase, app.wmClass, app.key)
                ? "：Paseo / Electron（经 PASEO_ELECTRON_FLAGS 传递 Wayland/ANGLE，避免触发 CLI 解析；开启沙盒兼容时追加 --no-sandbox）"
                : "：Electron/Chromium（Wayland/IME v3 与 ANGLE Vulkan；开启沙盒兼容时追加 --no-sandbox）");
        }
        if (r == DesktopLogic.RECIPE_ZED) {
            return src + "：Zed（伪 root 时注入 ZED_ALLOW_ROOT 并追加 --foreground）";
        }
        return src + "：X11（强制 GDK/Qt/SDL/Firefox/Electron 走 Xwayland 并移除 Zink 与 libzinkkopper.so 预加载）";
    }

    private Spinner recipeSpinner(String cur, AppCatalog.LinuxApp app) {
        String auto = "自动（当前：" + recipeShortName(app.recipe)
            + (app.recipe != DesktopLogic.RECIPE_NONE && app.recipeAutoDetected ? "，探测" : "") + "）";
        String[] opts = { auto, "禁用（不套用配方）", "Electron / Chromium", "Firefox", "Zed", "X11（Xwayland / 无 Zink）" };
        int sel = 0;
        for (int i = 1; i < RECIPE_KEYS.length; i++) {
            if (RECIPE_KEYS[i].equals(cur)) { sel = i; break; }
        }
        return makeSpinner(opts, sel);
    }

    private static String recipeValue(int pos) {
        return (pos >= 0 && pos < RECIPE_KEYS.length) ? RECIPE_KEYS[pos] : "";
    }

    private int[] physicalScreenSize() {
        if (Build.VERSION.SDK_INT >= 30 && getWindowManager() != null) {
            Rect b = getWindowManager().getMaximumWindowMetrics().getBounds();
            if (b.width() > 0 && b.height() > 0) return new int[]{ b.width(), b.height() };
        }
        android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
        return new int[]{ dm.widthPixels, dm.heightPixels };
    }

    private Spinner makeSpinner(String[] opts, int sel) {
        Spinner sp = new Spinner(this);
        ArrayAdapter<String> a = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item, opts);
        a.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        sp.setAdapter(a);
        sp.setSelection(sel);
        return sp;
    }

    private Spinner triSpinner(Boolean cur, boolean inherited) {
        String[] opts = { "跟随上级（当前" + (inherited ? "开启" : "关闭") + "）", "开启", "关闭" };
        return makeSpinner(opts, cur == null ? 0 : (cur ? 1 : 2));
    }

    private static Boolean triValue(int pos) {
        if (pos == 1) return Boolean.TRUE;
        if (pos == 2) return Boolean.FALSE;
        return null;
    }

    private int dp(float v) { return UiKit.dp(this, v); }
}
