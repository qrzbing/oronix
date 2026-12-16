package today.honkai.lgd;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Color;
import android.net.Uri;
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
import android.widget.ArrayAdapter;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;
import java.io.File;
import java.util.ArrayList;
import java.util.List;

public final class MainActivity extends Activity {
    private static final int REQ_IMPORT_TAR = 301;
    private static final int REQ_NOTIF = 302;
    private static final String STATE_TAB = "active_tab";

    private UiKit.Palette p;
    private int activeTab = 0;
    private int lastCols = 1;
    private TextView topTitle;
    private ImageView topAddBtn;
    private ScrollView scrollView;
    private FrameLayout scrollHost;
    private final LinearLayout[] navItems = new LinearLayout[3];
    private final ImageView[] navIcons = new ImageView[3];
    private final TextView[] navLabels = new TextView[3];
    private final Runnable stateListener = this::renderCurrentTab;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (savedInstanceState != null) activeTab = savedInstanceState.getInt(STATE_TAB, 0);
        p = UiKit.applyThemeAndBars(this);
        lastCols = UiKit.gridColumns(this);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(p.bg);

        /* --- Top Header Bar --- */
        FrameLayout topBar = new FrameLayout(this);
        topBar.setMinimumHeight(dp(52));

        topTitle = UiKit.text(this, "LGD", 19f, p.textPrimary, UiKit.SANS_BOLD);
        FrameLayout.LayoutParams tlp = new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER);
        topBar.addView(topTitle, tlp);

        topAddBtn = UiKit.iconButton(this, p, R.drawable.ic_add, p.textPrimary, "新建");
        FrameLayout.LayoutParams alp = new FrameLayout.LayoutParams(dp(40), dp(40), Gravity.END | Gravity.CENTER_VERTICAL);
        alp.setMarginEnd(dp(10));
        topAddBtn.setOnClickListener(v -> {
            if (activeTab == 0) showCreateInstanceDialog(null);
            else if (activeTab == 1) showImportImageDialog();
        });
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
        String[] labels = { "主页", "镜像", "设置" };
        for (int i = 0; i < 3; i++) {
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
        renderCurrentTab();
    }

    @Override
    protected void onPause() {
        WaylandServer.setForeground(this, false);
        LinuxService.removeStateListener(stateListener);
        super.onPause();
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (UiKit.isDark(this) != p.dark || UiKit.gridColumns(this) != lastCols) {
            recreate();
        }
    }

    private void selectTab(int idx) {
        activeTab = idx;
        int[] offIcons = { R.drawable.ic_home, R.drawable.ic_layers, R.drawable.ic_settings };
        int[] onIcons = { R.drawable.ic_home_filled, R.drawable.ic_layers_filled, R.drawable.ic_settings_filled };
        for (int i = 0; i < 3; i++) {
            boolean sel = i == idx;
            navIcons[i].setImageResource(sel ? onIcons[i] : offIcons[i]);
            navIcons[i].setImageTintList(ColorStateList.valueOf(sel ? p.textPrimary : p.textTertiary));
            navLabels[i].setTextColor(sel ? p.textPrimary : p.textTertiary);
            navLabels[i].setTypeface(sel ? UiKit.SANS_BOLD : UiKit.SANS_MED);
        }
        if (idx == 0) {
            topTitle.setText("LGD");
            topAddBtn.setVisibility(View.VISIBLE);
        } else if (idx == 1) {
            topTitle.setText("镜像");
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
        else if (activeTab == 1) scrollHost.addView(buildImagesTab());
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
        bannerInner.setPadding(dp(16), dp(14), dp(80), dp(14));
        bannerInner.setMinimumHeight(dp(64));

        String chipText = "lkernel · 免 Root · " + WaylandServer.gpuShortLabel(this);
        bannerInner.addView(UiKit.metaChip(this, p, chipText, R.drawable.ic_chip, true));
        int running = LinuxService.runningCount();
        if (running > 0) {
            bannerInner.addView(
                UiKit.pill(this, running + " 个运行中", p.greenPill, p.greenPillText, 0, 26, 11.5f, 8f),
                UiKit.lpWrap(this, 8, 0, 0, 0));
        }
        banner.addView(bannerInner, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER_VERTICAL));
        banner.setClickable(true);
        banner.setOnClickListener(v -> selectTab(2));
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.topMargin = dp(4);
        col.addView(banner, blp);

        List<Instance> instances = InstanceStore.list(this);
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

            TextView et = UiKit.text(this, "暂无 Linux 实例", 16f, p.textPrimary, UiKit.SANS_BOLD);
            et.setGravity(Gravity.CENTER);
            et.setPadding(0, dp(12), 0, dp(4));
            empty.addView(et);

            TextView es = UiKit.text(this, "支持 Arch Linux ARM、Ubuntu、Alpine、Nix 及自定义 rootfs，支持多实例并存。",
                13f, p.textSecondary, UiKit.SANS);
            es.setGravity(Gravity.CENTER);
            es.setPadding(0, 0, 0, dp(18));
            empty.addView(es);

            LinearLayout add = UiKit.tonalButton(this, "创建实例", R.drawable.ic_add, p.accentSoft, p.accentText, p.accentPressed);
            add.setOnClickListener(v -> showCreateInstanceDialog(null));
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

        FrameLayout badge = UiKit.distroBadge(this, p, inst.distroId, 48);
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
            int apps = LinuxService.runningAppCount(inst.id);
            chips.addView(UiKit.metaChip(this, p, apps > 0 ? apps + " 个运行中" : "已就绪", R.drawable.ic_apps, false),
                UiKit.lpWrap(this, 6, 0, 0, 0));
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

    private void openInstanceDetail(String instId) {
        Intent i = new Intent(this, InstanceDetailActivity.class);
        i.putExtra(InstanceDetailActivity.EXTRA_INSTANCE_ID, instId);
        startActivity(i);
    }

    /* ======================== TAB 1: IMAGES ======================== */

    private View buildImagesTab() {
        LinearLayout col = UiKit.centeredColumn(this, false);

        /* Runtime Card */
        LinearLayout rtCard = new LinearLayout(this);
        rtCard.setOrientation(LinearLayout.VERTICAL);
        rtCard.setBackground(UiKit.roundRect(this, p.surface, 20f));
        UiKit.clipRounded(rtCard, dp(20));

        rtCard.addView(imageRow(R.drawable.ic_box, 0xFF22A055, "lkernel 运行时",
            "免 Root ELF64 加载器 · seccomp · " + Distro.deviceAbi(),
            UiKit.pill(this, "已内置", p.surfaceMuted, p.textSecondary, 0, 28, 12f, 999f), null));
        rtCard.addView(UiKit.hairline(this, p, 56));
        boolean wlOn = WaylandServer.isRunning();
        rtCard.addView(imageRow(R.drawable.ic_gpu, p.accent, "Wayland 合成器",
            WaylandServer.gpuStatusLabel(this),
            UiKit.pill(this, wlOn ? "运行中" : "空闲",
                wlOn ? p.greenPill : p.surfaceMuted, wlOn ? p.greenPillText : p.textSecondary, 0, 28, 12f, 999f),
            null));
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.topMargin = dp(4);
        col.addView(rtCard, rlp);

        /* Host Kernel */
        col.addView(UiKit.sectionHeader(this, p, "宿主内核"));
        StructUtsname uts = Os.uname();
        int totalInst = InstanceStore.list(this).size();
        LinearLayout kCard = new LinearLayout(this);
        kCard.setOrientation(LinearLayout.VERTICAL);
        kCard.setBackground(UiKit.roundRect(this, p.surface, 20f));
        kCard.addView(imageRow(R.drawable.ic_chip, p.textSecondary,
            uts.sysname + " " + shortKernel(uts.release),
            uts.release + " · " + uts.machine + " · API " + Build.VERSION.SDK_INT,
            UiKit.pill(this, totalInst + " 个实例使用", p.accentSoft, p.accentText, 0, 26, 11.5f, 999f),
            null));
        col.addView(kCard, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        /* Mirror Source */
        col.addView(UiKit.sectionHeader(this, p, "镜像源"));
        MirrorLogic.MirrorSpec curMirror = Distro.activeMirror(this);
        LinearLayout mCard = groupedCard();
        mCard.addView(UiKit.settingsRow(this, p, curMirror.name, MirrorLogic.subtitle(curMirror),
            UiKit.chevron(this, p), v -> startActivity(new Intent(this, MirrorsActivity.class))));
        col.addView(mCard, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        /* System Images */
        col.addView(UiKit.sectionHeader(this, p, "系统镜像"));
        LinearLayout imgCard = new LinearLayout(this);
        imgCard.setOrientation(LinearLayout.VERTICAL);
        imgCard.setBackground(UiKit.roundRect(this, p.surface, 20f));
        UiKit.clipRounded(imgCard, dp(20));

        List<Distro> images = Distro.allImages(this);
        for (int i = 0; i < images.size(); i++) {
            Distro d = images.get(i);
            if (i > 0) imgCard.addView(UiKit.hairline(this, p, 56));
            boolean cached = Distro.isCached(this, d.id);
            int used = InstanceStore.countUsingImage(this, d.id);
            String sizeStr = cached
                ? ("已缓存 · " + InstanceStore.formatBytes(Distro.cachedTar(this, d.id).length()))
                : ("在线模板 · " + d.sizeHint);
            String sub = d.label + " · " + Distro.deviceAbi() + " · " + sizeStr;

            LinearLayout trailing = new LinearLayout(this);
            trailing.setOrientation(LinearLayout.HORIZONTAL);
            trailing.setGravity(Gravity.CENTER_VERTICAL);
            if (used > 0) {
                trailing.addView(UiKit.pill(this, used + " 个实例使用", p.accentSoft, p.accentText, 0, 26, 11.5f, 999f));
            }
            ImageView plus = UiKit.iconButton(this, p, R.drawable.ic_add, p.textPrimary, "创建实例");
            plus.setOnClickListener(v -> showCreateInstanceDialog(d));
            trailing.addView(plus, UiKit.lpWrap(this, 4, 0, 0, 0));

            imgCard.addView(imageRow(R.drawable.ic_stack, p.textSecondary, d.id, sub, trailing,
                v -> showImageActionsDialog(d, cached)));
        }
        col.addView(imgCard, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return col;
    }

    private View imageRow(int iconRes, int iconTint, String title, String subtitle,
                          View trailing, View.OnClickListener onClick) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(16), dp(14), dp(12), dp(14));
        if (onClick != null) {
            row.setBackground(UiKit.rippleRound(this, Color.TRANSPARENT, p.surfacePressed, 0));
            row.setClickable(true);
            row.setFocusable(true);
            row.setOnClickListener(onClick);
        }
        ImageView iv = new ImageView(this);
        iv.setImageResource(iconRes);
        iv.setImageTintList(ColorStateList.valueOf(iconTint));
        row.addView(iv, new LinearLayout.LayoutParams(dp(24), dp(24)));

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        TextView t = UiKit.text(this, title, 15.5f, p.textPrimary, UiKit.SANS_BOLD);
        texts.addView(t);
        TextView s = UiKit.text(this, subtitle, 12.5f, p.textSecondary, UiKit.SANS);
        s.setPadding(0, dp(2), 0, 0);
        texts.addView(s);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        tlp.setMarginStart(dp(16));
        tlp.setMarginEnd(dp(8));
        row.addView(texts, tlp);

        if (trailing != null) row.addView(trailing);
        return row;
    }

    private static String shortKernel(String rel) {
        if (rel == null) return "";
        int dash = rel.indexOf('-');
        return dash > 0 ? rel.substring(0, dash) : rel;
    }

    /* ======================== TAB 2: SETTINGS ======================== */

    private View buildSettingsTab() {
        LinearLayout col = UiKit.centeredColumn(this, false);

        /* Appearance */
        LinearLayout appCard = groupedCard();
        TextView themeVal = UiKit.text(this, Distro.themeLabel(Distro.getTheme(this)), 14f, p.textSecondary, UiKit.SANS);
        LinearLayout themeTrail = new LinearLayout(this);
        themeTrail.setGravity(Gravity.CENTER_VERTICAL);
        themeTrail.addView(themeVal);
        themeTrail.addView(UiKit.chevron(this, p), UiKit.lpWrap(this, 4, 0, 0, 0));
        appCard.addView(UiKit.settingsRow(this, p, "主题", null, themeTrail, v -> pickTheme()));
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
            "默认开启（有安全风险）。Firefox / VS Code 的嵌套 seccomp 与 lkernel 冲突，关闭后渲染进程将共享本应用权限；请勿同时授予全部文件访问，日常上网建议用原生浏览器。",
            sbSw, v -> sbSw.toggle()));
        col.addView(compatCard, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        /* Defaults */
        col.addView(UiKit.sectionHeader(this, p, "默认配置"));
        LinearLayout defCard = groupedCard();
        defCard.addView(UiKit.settingsRow(this, p, "镜像源",
            Distro.mirrorLabel(this) + "（下载与 apk/apt/pacman/nix）",
            UiKit.chevron(this, p), v -> startActivity(new Intent(this, MirrorsActivity.class))));
        defCard.addView(UiKit.hairline(this, p, 18));
        String proxy = Distro.getProxy(this);
        defCard.addView(UiKit.settingsRow(this, p, "HTTP 代理",
            proxy.isEmpty() ? "跟随系统代理（留空）" : proxy,
            UiKit.chevron(this, p), v -> editSingleText("HTTP 代理", "例如 192.168.31.2:7890（留空直连）", proxy, val -> {
                Distro.setProxy(this, val);
                Distro.syncAllInstalled(this);
                renderCurrentTab();
            })));
        defCard.addView(UiKit.hairline(this, p, 18));
        String lang = Distro.getLang(this);
        defCard.addView(UiKit.settingsRow(this, p, "语言环境 (LANG)",
            lang.isEmpty() ? ("默认 " + DesktopLogic.DEFAULT_LANG + "（留空保留实例 /etc/locale.conf）")
                : (lang + "（Arch 非 C.UTF-8 需先执行 locale-gen）"),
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
        int bindCount = Distro.parseBinds(Distro.getBindsRaw(this)).length;
        defCard.addView(UiKit.settingsRow(this, p, "默认绑定挂载",
            bindCount == 0 ? "无" : ("已配置 " + bindCount + " 条（host:guest）"),
            UiKit.chevron(this, p), v -> editMultiText("默认绑定挂载", Distro.defaultBinds(), Distro.getBindsRaw(this), val -> {
                Distro.setBindsRaw(this, val);
                Distro.syncAllInstalled(this);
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
        Switch zinkSw = new Switch(this);
        zinkSw.setChecked(Distro.isZinkEnabled(this));
        zinkSw.setOnCheckedChangeListener((b, on) -> {
            Distro.setZinkEnabled(this, on);
            Distro.syncAllInstalled(this);
        });
        defCard.addView(UiKit.settingsRow(this, p, "启用 Zink (OpenGL / GLES)",
            "通过 Vulkan Turnip + Kopper 垫片硬件加速 OpenGL 应用",
            zinkSw, v -> zinkSw.toggle()));
        col.addView(defCard, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        /* Service & Permissions */
        col.addView(UiKit.sectionHeader(this, p, "管理服务"));
        LinearLayout svcCard = groupedCard();
        int runCnt = LinuxService.runningCount();
        int winCnt = WaylandServer.windowCount();
        svcCard.addView(UiKit.settingsRow(this, p, "连接状态",
            runCnt > 0 ? ("运行中 · " + runCnt + " 个实例 · " + winCnt + " 个窗口") : "空闲（无运行中实例）",
            UiKit.text(this, "PID " + Process.myPid(), 13.5f, p.textSecondary, UiKit.SANS_MED),
            null));
        svcCard.addView(UiKit.hairline(this, p, 18));
        svcCard.addView(UiKit.settingsRow(this, p, "图形与运行时",
            WaylandServer.gpuStatusLabel(this),
            UiKit.text(this, "lkernel", 13.5f, p.textSecondary, UiKit.SANS_MED),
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
        if (Build.VERSION.SDK_INT >= 30) {
            svcCard.addView(UiKit.hairline(this, p, 18));
            boolean granted = Environment.isExternalStorageManager();
            svcCard.addView(UiKit.settingsRow(this, p, "全部文件访问权限",
                granted ? "已授权（若开启浏览器无沙盒，建议仅按需挂载子目录）" : "未授权（推荐；仅在需访问 /mnt/sdcard 时开启）",
                UiKit.chevron(this, p), v -> {
                    try {
                        startActivity(new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                            Uri.parse("package:" + getPackageName())));
                    } catch (Throwable ignored) {}
                }));
        }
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
        aboutCard.addView(UiKit.settingsRow(this, p, "LGD",
            "Linux Gui on anDroid · 免 Root 运行原生 Linux 图形应用。",
            UiKit.text(this, "0.2.0", 13.5f, p.textSecondary, UiKit.SANS_MED),
            null));
        aboutCard.addView(UiKit.hairline(this, p, 18));
        aboutCard.addView(UiKit.settingsRow(this, p, "包名", "today.honkai.lgd", null, null));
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

    private interface TextConsumer { void accept(String val); }

    private void editSingleText(String title, String hint, String current, TextConsumer onSave) {
        LinearLayout box = dialogBox();
        EditText et = new EditText(this);
        et.setSingleLine(true);
        et.setHint(hint);
        et.setText(current);
        box.addView(et);
        new AlertDialog.Builder(this)
            .setTitle(title)
            .setView(box)
            .setPositiveButton("保存", (d, w) -> onSave.accept(et.getText().toString().trim()))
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

    private void showCreateInstanceDialog(Distro preselected) {
        List<Distro> images = Distro.allImages(this);
        if (images.isEmpty()) {
            Toast.makeText(this, "当前 CPU 架构不受支持: " + Distro.deviceAbi(), Toast.LENGTH_LONG).show();
            return;
        }
        LinearLayout box = dialogBox();

        TextView l1 = UiKit.text(this, "系统镜像", 13f, p.textSecondary, UiKit.SANS_MED);
        box.addView(l1);
        Spinner spin = new Spinner(this);
        List<String> labels = new ArrayList<>();
        int selIdx = 0;
        for (int i = 0; i < images.size(); i++) {
            Distro d = images.get(i);
            boolean cached = Distro.isCached(this, d.id);
            labels.add(d.label + (cached ? "（已缓存）" : "（" + d.sizeHint + "）"));
            if (preselected != null && preselected.id.equals(d.id)) selIdx = i;
        }
        ArrayAdapter<String> adapter = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item, labels);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        spin.setAdapter(adapter);
        spin.setSelection(selIdx);
        box.addView(spin);

        TextView l2 = UiKit.text(this, "实例名称", 13f, p.textSecondary, UiKit.SANS_MED);
        l2.setPadding(0, dp(12), 0, 0);
        box.addView(l2);
        EditText nameEt = new EditText(this);
        nameEt.setSingleLine(true);
        nameEt.setHint(images.get(selIdx).label);
        box.addView(nameEt);

        TextView l3 = UiKit.text(this, "自定义 .tar.gz URL（可选，覆盖内置镜像源）", 13f, p.textSecondary, UiKit.SANS_MED);
        l3.setPadding(0, dp(12), 0, 0);
        box.addView(l3);
        EditText urlEt = new EditText(this);
        urlEt.setSingleLine(true);
        urlEt.setHint("https://.../rootfs.tar.gz");
        box.addView(urlEt);

        new AlertDialog.Builder(this)
            .setTitle("创建实例")
            .setView(box)
            .setPositiveButton("创建", (d, w) -> {
                Distro chosen = images.get(Math.max(0, spin.getSelectedItemPosition()));
                String name = nameEt.getText().toString().trim();
                String url = urlEt.getText().toString().trim();
                runWithProgress("正在创建实例", listener -> {
                    Distro.createInstance(getApplicationContext(), chosen, name, url, listener);
                });
            })
            .setNegativeButton("取消", null)
            .show();
    }

    private void showImageActionsDialog(Distro d, boolean cached) {
        List<String> opts = new ArrayList<>();
        opts.add("从此镜像创建实例");
        if (d.builtin) opts.add(cached ? "重新下载镜像缓存" : "仅下载镜像缓存");
        if (cached && !"nix".equals(d.id)) opts.add("删除缓存包");
        new AlertDialog.Builder(this)
            .setTitle(d.label)
            .setItems(opts.toArray(new String[0]), (dlg, which) -> {
                String choice = opts.get(which);
                if (choice.startsWith("从此镜像")) {
                    showCreateInstanceDialog(d);
                } else if (choice.contains("下载")) {
                    runWithProgress("下载 " + d.label, l -> {
                        Distro.ensureImageTar(getApplicationContext(), d, "", true, l);
                        l.onStage("下载完成", 100);
                    });
                } else if (choice.contains("删除")) {
                    Distro.deleteCached(this, d.id);
                    renderCurrentTab();
                    Toast.makeText(this, "已删除缓存", Toast.LENGTH_SHORT).show();
                }
            })
            .show();
    }

    @SuppressWarnings("deprecation")
    private void showImportImageDialog() {
        String[] opts = { "从本地选择 .tar.gz 文件", "通过 URL 下载自定义镜像" };
        new AlertDialog.Builder(this)
            .setTitle("添加镜像")
            .setItems(opts, (d, which) -> {
                if (which == 0) {
                    Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                    i.addCategory(Intent.CATEGORY_OPENABLE);
                    i.setType("*/*");
                    try { startActivityForResult(i, REQ_IMPORT_TAR); }
                    catch (Throwable t) { Toast.makeText(this, "无法打开文件选择器", Toast.LENGTH_SHORT).show(); }
                } else {
                    LinearLayout box = dialogBox();
                    EditText idEt = new EditText(this);
                    idEt.setSingleLine(true);
                    idEt.setHint("镜像名称（例如 debian-sid）");
                    box.addView(idEt);
                    EditText urlEt = new EditText(this);
                    urlEt.setSingleLine(true);
                    urlEt.setHint("https://.../rootfs.tar.gz");
                    box.addView(urlEt);
                    new AlertDialog.Builder(this)
                        .setTitle("下载自定义镜像")
                        .setView(box)
                        .setPositiveButton("下载", (d2, w) -> {
                            String slug = InstanceStore.sanitizeId(idEt.getText().toString());
                            if (slug.isEmpty() || Distro.findTemplate(slug) != null) {
                                slug = "custom-" + (slug.isEmpty() ? (System.currentTimeMillis() % 10000) : slug);
                            }
                            String url = urlEt.getText().toString().trim();
                            if (url.isEmpty()) return;
                            Distro custom = new Distro(slug, slug, "/bin/sh", "", false);
                            runWithProgress("下载 " + slug, l -> {
                                Distro.ensureImageTar(getApplicationContext(), custom, url, true, l);
                                l.onStage("下载完成", 100);
                            });
                        })
                        .setNegativeButton("取消", null)
                        .show();
                }
            })
            .show();
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == REQ_IMPORT_TAR && res == RESULT_OK && data != null && data.getData() != null) {
            Uri uri = data.getData();
            String last = uri.getLastPathSegment();
            String guess = "custom";
            if (last != null) {
                int sl = last.lastIndexOf('/');
                if (sl >= 0) last = last.substring(sl + 1);
                if (last.endsWith(".tar.gz")) last = last.substring(0, last.length() - 7);
                else if (last.endsWith(".tgz")) last = last.substring(0, last.length() - 4);
                String s = InstanceStore.sanitizeId(last);
                if (!s.isEmpty()) guess = s;
            }
            String finalGuess = guess;
            editSingleText("为导入的镜像命名", "例如 debian", finalGuess, name -> {
                String id = name.isEmpty() ? finalGuess : name;
                runWithProgress("导入镜像", l -> Distro.importImageUri(getApplicationContext(), uri, id, l));
            });
        }
    }

    @Override
    public void onRequestPermissionsResult(int req, String[] perms, int[] grants) {
        super.onRequestPermissionsResult(req, perms, grants);
        if (req == REQ_NOTIF) renderCurrentTab();
    }

    private interface ProgressTask { void run(Distro.InstallListener listener) throws Exception; }

    private void runWithProgress(String title, ProgressTask task) {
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
                });
            } catch (Throwable t) {
                runOnUiThread(() -> {
                    if (dlg.isShowing()) dlg.dismiss();
                    new AlertDialog.Builder(this)
                        .setTitle("操作失败")
                        .setMessage(t.getMessage() != null ? t.getMessage() : t.toString())
                        .setPositiveButton("确定", null)
                        .show();
                });
            }
        }, "LgdTask").start();
    }

    private LinearLayout dialogBox() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(22), dp(14), dp(22), dp(6));
        return box;
    }

    private int dp(float v) { return UiKit.dp(this, v); }
}
