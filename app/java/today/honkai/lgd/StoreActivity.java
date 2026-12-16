package today.honkai.lgd;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.PopupMenu;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/** Thin Nix GUI store MVP: single locked rev per source, local TSV search, --max-jobs 0 install & whitelist. */
public final class StoreActivity extends Activity {
    static final String EXTRA_INSTANCE_ID = "instance_id";

    private static final int TAB_BROWSE = 0;
    private static final int TAB_INSTALLED = 1;
    private static final int TAB_WHITELIST = 2;
    private static final int SEARCH_LIMIT = 200;
    private static final String[] QUICK_TAGS = { "firefox", "kitty", "foot", "ghidra", "inkscape", "hello" };

    private final Handler main = new Handler(Looper.getMainLooper());
    private final AtomicInteger searchGen = new AtomicInteger();
    private final AtomicReference<Distro.CancelToken> activeOp = new AtomicReference<>();

    private UiKit.Palette p;
    private String instanceId;
    private Instance instance;
    private String sourceId = NixStoreLogic.DEFAULT_SOURCE_ID;
    private NixStoreLogic.SourceSpec sourceSpec = NixStoreLogic.SourceSpec.nixosUnstable();
    private NixStoreLogic.SourceState sourceState;
    private int indexedCount = -1;
    private int activeTab = TAB_BROWSE;
    private String searchQuery = "";
    private Runnable pendingSearch;

    private List<NixStoreLogic.PkgRow> browseRows = Collections.emptyList();
    private int browseTotal;
    private List<NixStoreLogic.InstalledPkg> installedAll = Collections.emptyList();
    private List<NixStoreLogic.InstalledPkg> installedFiltered = Collections.emptyList();
    private final Map<String, NixStoreLogic.InstalledPkg> installedByAttr = new HashMap<>();
    private final Set<String> whitelist = new TreeSet<>();
    private List<String> whitelistList = Collections.emptyList();

    private TextView sourceChip;
    private TextView metaLine;
    private final TextView[] tabViews = new TextView[3];
    private LinearLayout searchBar;
    private EditText searchEt;
    private ImageView clearBtn;
    private LinearLayout whitelistBar;
    private TextView statusHint;
    private LinearLayout emptyBox;
    private ListView listView;
    private StoreAdapter adapter;

    static void open(Context ctx, String instId) {
        Intent i = new Intent(ctx, StoreActivity.class);
        i.putExtra(EXTRA_INSTANCE_ID, instId);
        ctx.startActivity(i);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        instanceId = getIntent().getStringExtra(EXTRA_INSTANCE_ID);
        instance = InstanceStore.find(this, instanceId);
        if (instance == null) {
            Toast.makeText(this, "实例不存在", Toast.LENGTH_SHORT).show();
            finish();
            return;
        }
        Distro.sharedNixDir(this);
        sourceSpec = NixStoreRepo.findSource(this, sourceId);
        sourceState = NixStoreRepo.loadSource(this, sourceId);
        whitelist.addAll(Distro.getBuildWhitelist(this));
        p = UiKit.applyThemeAndBars(this);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(p.bg);

        /* Top bar */
        LinearLayout topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout topInner = new LinearLayout(this);
        topInner.setOrientation(LinearLayout.HORIZONTAL);
        topInner.setGravity(Gravity.CENTER_VERTICAL);
        int side = sidePad();
        topInner.setPadding(Math.max(dp(4), side - dp(8)), dp(6), Math.max(dp(4), side - dp(8)), dp(6));

        ImageView backBtn = UiKit.iconButton(this, p, R.drawable.ic_back, p.textPrimary, "返回");
        backBtn.setOnClickListener(v -> finish());
        topInner.addView(backBtn);

        LinearLayout titleBox = new LinearLayout(this);
        titleBox.setOrientation(LinearLayout.VERTICAL);
        TextView title = UiKit.text(this, "软件包商店", 19f, p.textPrimary, UiKit.SANS_BOLD);
        TextView sub = UiKit.text(this, instance.name, 12f, p.textSecondary, UiKit.SANS);
        UiKit.ellipsizeSingle(title);
        UiKit.ellipsizeSingle(sub);
        titleBox.addView(title);
        titleBox.addView(sub);
        LinearLayout.LayoutParams ttlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        ttlp.setMarginStart(dp(6));
        topInner.addView(titleBox, ttlp);

        ImageView refreshBtn = UiKit.iconButton(this, p, R.drawable.ic_refresh, p.textPrimary, "刷新源");
        refreshBtn.setOnClickListener(v -> startRefreshSource());
        ImageView moreBtn = UiKit.iconButton(this, p, R.drawable.ic_more, p.textPrimary, "更多");
        moreBtn.setOnClickListener(this::showMoreMenu);
        topInner.addView(refreshBtn);
        topInner.addView(moreBtn, UiKit.lpWrap(this, 2, 0, 0, 0));
        topBar.addView(topInner, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(topBar, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        /* Controls column */
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.VERTICAL);
        header.setPadding(side, dp(2), side, dp(6));

        LinearLayout srcRow = new LinearLayout(this);
        srcRow.setOrientation(LinearLayout.HORIZONTAL);
        srcRow.setGravity(Gravity.CENTER_VERTICAL);
        sourceChip = UiKit.text(this, sourceId + " ▾", 12.5f, p.accentText, UiKit.SANS_MED);
        sourceChip.setBackground(UiKit.rippleRound(this, p.accentSoft, p.accentPressed, 999f));
        sourceChip.setPadding(dp(12), dp(5), dp(12), dp(5));
        sourceChip.setClickable(true);
        sourceChip.setOnClickListener(this::showSourceMenu);
        srcRow.addView(sourceChip);

        metaLine = UiKit.text(this, "", 12f, p.textSecondary, UiKit.SANS);
        UiKit.ellipsizeSingle(metaLine);
        LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        mlp.setMarginStart(dp(10));
        srcRow.addView(metaLine, mlp);
        header.addView(srcRow, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        /* 3-tab bar */
        LinearLayout tabs = new LinearLayout(this);
        tabs.setOrientation(LinearLayout.HORIZONTAL);
        tabs.setBackground(UiKit.roundRect(this, p.surfaceMuted, 14f));
        tabs.setPadding(dp(3), dp(3), dp(3), dp(3));
        String[] labels = { "浏览", "已安装", "白名单" };
        for (int i = 0; i < 3; i++) {
            final int idx = i;
            TextView tv = UiKit.text(this, labels[i], 13f, p.textSecondary, UiKit.SANS_MED);
            tv.setGravity(Gravity.CENTER);
            tv.setPadding(dp(8), dp(7), dp(8), dp(7));
            tv.setClickable(true);
            tv.setOnClickListener(v -> selectTab(idx));
            tabViews[i] = tv;
            tabs.addView(tv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        }
        LinearLayout.LayoutParams tabLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tabLp.topMargin = dp(10);
        header.addView(tabs, tabLp);

        /* Search bar */
        searchBar = new LinearLayout(this);
        searchBar.setOrientation(LinearLayout.HORIZONTAL);
        searchBar.setGravity(Gravity.CENTER_VERTICAL);
        searchBar.setBackground(UiKit.roundRect(this, p.surface, 14f));
        searchBar.setMinimumHeight(dp(44));
        searchBar.setPadding(dp(12), dp(2), dp(6), dp(2));
        ImageView sIcon = new ImageView(this);
        sIcon.setImageResource(R.drawable.ic_search);
        sIcon.setImageTintList(ColorStateList.valueOf(p.textTertiary));
        searchBar.addView(sIcon, new LinearLayout.LayoutParams(dp(18), dp(18)));

        searchEt = new EditText(this);
        searchEt.setBackground(null);
        searchEt.setSingleLine(true);
        searchEt.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        searchEt.setHint("搜索 Nix 软件包（例如 firefox、kitty）");
        searchEt.setHintTextColor(p.textTertiary);
        searchEt.setTextColor(p.textPrimary);
        searchEt.setTextSize(14f);
        searchEt.setTypeface(UiKit.SANS);
        searchEt.setPadding(dp(10), dp(6), dp(6), dp(6));
        searchEt.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void afterTextChanged(Editable s) {
                searchQuery = s != null ? s.toString().trim() : "";
                clearBtn.setVisibility(searchQuery.isEmpty() ? View.GONE : View.VISIBLE);
                scheduleQuery();
            }
        });
        searchBar.addView(searchEt, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        clearBtn = UiKit.iconButton(this, p, R.drawable.ic_close, p.textTertiary, "清空搜索");
        clearBtn.setLayoutParams(new LinearLayout.LayoutParams(dp(34), dp(34)));
        clearBtn.setPadding(dp(8), dp(8), dp(8), dp(8));
        clearBtn.setVisibility(View.GONE);
        clearBtn.setOnClickListener(v -> searchEt.setText(""));
        searchBar.addView(clearBtn);

        LinearLayout.LayoutParams sblp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sblp.topMargin = dp(10);
        header.addView(searchBar, sblp);

        /* Whitelist bar */
        whitelistBar = new LinearLayout(this);
        whitelistBar.setOrientation(LinearLayout.HORIZONTAL);
        whitelistBar.setGravity(Gravity.CENTER_VERTICAL);
        whitelistBar.setBackground(UiKit.roundRect(this, p.surface, 14f));
        whitelistBar.setPadding(dp(14), dp(10), dp(10), dp(10));
        TextView wlDesc = UiKit.text(this,
            "白名单内的包在确认待构建列表后允许 --max-jobs 1 本地修补/编译；其余强制 --max-jobs 0。",
            12f, p.textSecondary, UiKit.SANS);
        whitelistBar.addView(wlDesc, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout addWlBtn = UiKit.tonalButton(this, "添加", R.drawable.ic_add, p.accentSoft, p.accentText, p.accentPressed);
        addWlBtn.setOnClickListener(v -> showAddWhitelistDialog());
        whitelistBar.addView(addWlBtn, UiKit.lpWrap(this, 8, 0, 0, 0));
        whitelistBar.setVisibility(View.GONE);
        header.addView(whitelistBar, sblp);

        statusHint = UiKit.text(this, "", 12f, p.textTertiary, UiKit.SANS);
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hlp.topMargin = dp(8);
        hlp.setMarginStart(dp(4));
        header.addView(statusHint, hlp);

        root.addView(header, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        /* Empty state & ListView */
        emptyBox = new LinearLayout(this);
        emptyBox.setOrientation(LinearLayout.VERTICAL);
        emptyBox.setGravity(Gravity.CENTER_HORIZONTAL);
        emptyBox.setPadding(side + dp(8), dp(28), side + dp(8), dp(20));
        root.addView(emptyBox, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        listView = new ListView(this);
        listView.setDivider(null);
        listView.setDividerHeight(0);
        listView.setClipToPadding(false);
        listView.setPadding(side, dp(2), side, dp(20));
        listView.setSelector(android.R.color.transparent);
        adapter = new StoreAdapter();
        listView.setAdapter(adapter);
        root.addView(listView, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        setContentView(root);
        UiKit.applySystemBarInsets(root, (l, t, r, b) -> {
            topBar.setPadding(l, t, r, 0);
            header.setPadding(l + side, dp(2), r + side, dp(6));
            listView.setPadding(l + side, dp(2), r + side, b + dp(20));
        });

        updateTabs();
        reloadStateAsync();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (sourceState != null) updateHeaderMeta();
    }

    @Override
    protected void onDestroy() {
        if (pendingSearch != null) main.removeCallbacks(pendingSearch);
        Distro.CancelToken tok = activeOp.getAndSet(null);
        if (tok != null) tok.cancel();
        super.onDestroy();
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (UiKit.isDark(this) != p.dark && activeOp.get() == null) recreate();
    }

    private void reloadStateAsync() {
        Context app = getApplicationContext();
        Instance inst = this.instance;
        String sid = this.sourceId;
        runBg("LoadStore", () -> {
            NixStoreLogic.SourceSpec spec = NixStoreRepo.findSource(app, sid);
            NixStoreLogic.SourceState st = NixStoreRepo.loadSource(app, spec.id);
            NixStoreRepo.ensureDefaultSourcePinned(app, st);
            int cnt = NixStoreRepo.countIndexedPackages(app, st);
            List<NixStoreLogic.InstalledPkg> installed = NixStoreRepo.listInstalled(app, inst);
            Set<String> wl = Distro.getBuildWhitelist(app);
            main.post(() -> {
                if (isFinishing() || isDestroyed()) return;
                sourceSpec = spec;
                sourceId = spec.id;
                sourceState = st;
                indexedCount = cnt;
                installedAll = installed;
                rebuildInstalledMap();
                whitelist.clear();
                whitelist.addAll(wl);
                whitelistList = new ArrayList<>(whitelist);
                updateHeaderMeta();
                updateTabs();
                applyFilterNow();
            });
        });
    }

    private void rebuildInstalledMap() {
        installedByAttr.clear();
        for (NixStoreLogic.InstalledPkg pkg : installedAll) {
            if (!pkg.attr.isEmpty()) installedByAttr.putIfAbsent(pkg.attr, pkg);
            if (!pkg.profileKey.isEmpty()) installedByAttr.putIfAbsent(pkg.profileKey, pkg);
        }
    }

    private void updateHeaderMeta() {
        String label = sourceSpec != null ? sourceSpec.name : sourceId;
        sourceChip.setText(label + " ▾");
        String rev = sourceState != null ? sourceState.shortRev() : "未锁定";
        String countPart = indexedCount >= 0
            ? String.format(Locale.US, "%,d 包", indexedCount)
            : "未拉取索引";
        String origin = (sourceSpec != null && sourceSpec.isFlake())
            ? sourceSpec.flakeUrl
            : Distro.effectiveMirror(this, instance).name;
        metaLine.setText(rev + " · " + countPart + " · " + origin);
    }

    private void selectTab(int tab) {
        activeTab = tab;
        updateTabs();
        searchBar.setVisibility(tab == TAB_WHITELIST ? View.GONE : View.VISIBLE);
        whitelistBar.setVisibility(tab == TAB_WHITELIST ? View.VISIBLE : View.GONE);
        searchEt.setHint(tab == TAB_INSTALLED ? "筛选已安装的软件包" : "搜索 Nix 软件包（例如 firefox、kitty）");
        applyFilterNow();
    }

    private void updateTabs() {
        String[] labels = {
            "浏览",
            "已安装 (" + installedAll.size() + ")",
            "白名单 (" + whitelist.size() + ")"
        };
        for (int i = 0; i < 3; i++) {
            boolean sel = (i == activeTab);
            tabViews[i].setText(labels[i]);
            tabViews[i].setTextColor(sel ? p.textPrimary : p.textSecondary);
            tabViews[i].setBackground(sel ? UiKit.roundRect(this, p.surface, 11f) : null);
        }
    }

    private void scheduleQuery() {
        if (pendingSearch != null) main.removeCallbacks(pendingSearch);
        if (activeTab == TAB_INSTALLED) {
            applyFilterNow();
            return;
        }
        pendingSearch = this::runBrowseSearch;
        main.postDelayed(pendingSearch, 150);
    }

    private void applyFilterNow() {
        if (activeTab == TAB_BROWSE) {
            runBrowseSearch();
        } else if (activeTab == TAB_INSTALLED) {
            String q = searchQuery.toLowerCase(Locale.ROOT);
            List<NixStoreLogic.InstalledPkg> out = new ArrayList<>();
            for (NixStoreLogic.InstalledPkg pkg : installedAll) {
                if (q.isEmpty()
                        || pkg.attr.toLowerCase(Locale.ROOT).contains(q)
                        || pkg.profileKey.toLowerCase(Locale.ROOT).contains(q)
                        || pkg.storePath.toLowerCase(Locale.ROOT).contains(q)) {
                    out.add(pkg);
                }
            }
            installedFiltered = out;
            statusHint.setText(out.isEmpty() ? "" : ("共 " + out.size() + " 个已安装包"));
            renderEmptyAndList();
        } else {
            whitelistList = new ArrayList<>(whitelist);
            statusHint.setText(whitelistList.isEmpty() ? "" : ("共 " + whitelistList.size() + " 项白名单"));
            renderEmptyAndList();
        }
    }

    private void runBrowseSearch() {
        int gen = searchGen.incrementAndGet();
        if (indexedCount < 0 || searchQuery.isEmpty()) {
            browseRows = Collections.emptyList();
            browseTotal = 0;
            statusHint.setText("");
            renderEmptyAndList();
            return;
        }
        String q = searchQuery;
        NixStoreLogic.SourceState st = sourceState;
        Context app = getApplicationContext();
        statusHint.setText("搜索中...");
        runBg("SearchStore", () -> {
            try {
                NixStoreLogic.SearchResult res = NixStoreRepo.search(app, st, q, SEARCH_LIMIT);
                main.post(() -> {
                    if (isFinishing() || isDestroyed() || gen != searchGen.get() || activeTab != TAB_BROWSE) return;
                    browseRows = res.rows;
                    browseTotal = res.totalMatches;
                    statusHint.setText(res.totalMatches == 0 ? ""
                        : (res.totalMatches > res.rows.size()
                            ? String.format(Locale.US, "共 %,d 项，显示前 %d 项", res.totalMatches, res.rows.size())
                            : String.format(Locale.US, "共 %,d 项", res.totalMatches)));
                    renderEmptyAndList();
                });
            } catch (Throwable t) {
                main.post(() -> {
                    if (gen == searchGen.get()) statusHint.setText("搜索失败：" + t.getMessage());
                });
            }
        });
    }

    private void renderEmptyAndList() {
        emptyBox.removeAllViews();
        int count = adapter.getCount();
        if (count > 0) {
            emptyBox.setVisibility(View.GONE);
            listView.setVisibility(View.VISIBLE);
            adapter.notifyDataSetChanged();
            return;
        }
        listView.setVisibility(View.GONE);
        emptyBox.setVisibility(View.VISIBLE);
        if (activeTab == TAB_BROWSE) {
            if (indexedCount < 0) {
                String label = sourceSpec != null ? sourceSpec.name : sourceId;
                TextView tv = UiKit.text(this,
                    "尚未拉取 " + label + " 软件包索引\n当前锁定版本：" + sourceState.shortRev(),
                    14f, p.textSecondary, UiKit.SANS);
                tv.setGravity(Gravity.CENTER);
                emptyBox.addView(tv);
                LinearLayout btn = UiKit.tonalButton(this, "拉取索引", R.drawable.ic_download,
                    p.accentSoft, p.accentText, p.accentPressed);
                btn.setOnClickListener(v -> startRefreshSource());
                emptyBox.addView(btn, UiKit.lpWrap(this, 0, 14, 0, 0));
            } else if (searchQuery.isEmpty()) {
                TextView tv = UiKit.text(this,
                    String.format(Locale.US, "输入关键词搜索 %,d 个软件包（仅显示兼容当前架构且非 broken 的包）", indexedCount),
                    13.5f, p.textSecondary, UiKit.SANS);
                tv.setGravity(Gravity.CENTER);
                emptyBox.addView(tv);
                if (NixStoreLogic.DEFAULT_SOURCE_ID.equals(sourceId)) addQuickTagRows(emptyBox);
            } else {
                TextView tv = UiKit.text(this, "未找到匹配「" + searchQuery + "」的软件包",
                    14f, p.textSecondary, UiKit.SANS);
                tv.setGravity(Gravity.CENTER);
                emptyBox.addView(tv);
            }
        } else if (activeTab == TAB_INSTALLED) {
            String msg = searchQuery.isEmpty() ? "当前实例尚未安装任何 Nix profile 软件包" : "没有匹配的已安装包";
            emptyBox.addView(UiKit.text(this, msg, 14f, p.textSecondary, UiKit.SANS));
        } else {
            emptyBox.addView(UiKit.text(this, "白名单为空（所有包均强制 --max-jobs 0）", 14f, p.textSecondary, UiKit.SANS));
        }
        adapter.notifyDataSetChanged();
    }

    private void addQuickTagRows(LinearLayout parent) {
        for (int i = 0; i < QUICK_TAGS.length; i += 3) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER);
            for (int j = i; j < Math.min(i + 3, QUICK_TAGS.length); j++) {
                final String tag = QUICK_TAGS[j];
                TextView chip = UiKit.text(this, tag, 12.5f, p.textPrimary, UiKit.SANS_MED);
                chip.setBackground(UiKit.rippleRound(this, p.surface, p.surfacePressed, 999f));
                chip.setPadding(dp(14), dp(6), dp(14), dp(6));
                chip.setClickable(true);
                chip.setOnClickListener(v -> {
                    searchEt.setText(tag);
                    searchEt.setSelection(tag.length());
                });
                row.addView(chip, UiKit.lpWrap(this, 4, 0, 4, 0));
            }
            parent.addView(row, UiKit.lpWrap(this, 0, i == 0 ? 14 : 8, 0, 0));
        }
    }

    /* ======================== MENUS & OPERATIONS ======================== */

    private void showSourceMenu(View anchor) {
        List<NixStoreLogic.SourceSpec> all = NixStoreRepo.allSources(this);
        PopupMenu pm = new PopupMenu(this, anchor);
        for (int i = 0; i < all.size(); i++) {
            NixStoreLogic.SourceSpec s = all.get(i);
            pm.getMenu().add(0, i + 1, i, (s.id.equals(sourceId) ? "✓ " : "") + s.name);
        }
        int manageId = all.size() + 1;
        pm.getMenu().add(0, manageId, all.size(), "+ 管理 / 添加软件源...");
        pm.setOnMenuItemClickListener(item -> {
            int id = item.getItemId();
            if (id == manageId) {
                showManageSourcesDialog();
            } else if (id >= 1 && id <= all.size()) {
                sourceSpec = all.get(id - 1);
                sourceId = sourceSpec.id;
                reloadStateAsync();
            }
            return true;
        });
        pm.show();
    }

    private void showManageSourcesDialog() {
        List<NixStoreLogic.SourceSpec> custom = Distro.getCustomSources(this);
        boolean hasNur = false;
        for (NixStoreLogic.SourceSpec s : custom) {
            if (NixStoreLogic.PRESET_NUR_ID.equals(s.id)) { hasNur = true; break; }
        }
        String[] labels = new String[custom.size()];
        for (int i = 0; i < custom.size(); i++) {
            NixStoreLogic.SourceSpec s = custom.get(i);
            labels[i] = s.name + " (" + s.flakeUrl + ")";
        }
        AlertDialog.Builder b = new AlertDialog.Builder(this).setTitle("管理自定义软件源");
        if (custom.isEmpty()) {
            b.setMessage("当前仅有内置 nixos-unstable。可一键添加 NUR 官方源，或添加任意自定义 Flake 源（如 github:owner/repo 或 path:/root/my-flake）。");
        } else {
            b.setItems(labels, (d, which) -> showCustomSourceActions(custom.get(which)));
        }
        b.setPositiveButton("添加 Flake 源", (d, w) -> showSourceDialog(null));
        if (!hasNur) {
            b.setNeutralButton("添加 NUR", (d, w) -> {
                List<NixStoreLogic.SourceSpec> next = new ArrayList<>(custom);
                NixStoreLogic.SourceSpec nur = NixStoreLogic.SourceSpec.nurPreset();
                next.add(nur);
                Distro.saveCustomSources(this, next);
                sourceSpec = nur;
                sourceId = nur.id;
                reloadStateAsync();
                Toast.makeText(this, "已添加 NUR 源，请点击「拉取索引」（需可访问 GitHub 或配置代理）", Toast.LENGTH_LONG).show();
            });
        }
        b.setNegativeButton("关闭", null);
        b.show();
    }

    private void showCustomSourceActions(NixStoreLogic.SourceSpec spec) {
        String[] opts = { "切换到此源", "编辑", "删除" };
        new AlertDialog.Builder(this)
            .setTitle(spec.name)
            .setItems(opts, (d, which) -> {
                if (which == 0) {
                    sourceSpec = spec;
                    sourceId = spec.id;
                    reloadStateAsync();
                } else if (which == 1) {
                    showSourceDialog(spec);
                } else {
                    List<NixStoreLogic.SourceSpec> list = Distro.getCustomSources(this);
                    list.removeIf(x -> x.id.equals(spec.id));
                    Distro.saveCustomSources(this, list);
                    NixStoreRepo.deleteCustomSourceState(getApplicationContext(), spec.id);
                    if (spec.id.equals(sourceId)) {
                        sourceSpec = NixStoreLogic.SourceSpec.nixosUnstable();
                        sourceId = sourceSpec.id;
                    }
                    reloadStateAsync();
                    Toast.makeText(this, "已删除软件源 " + spec.name, Toast.LENGTH_SHORT).show();
                }
            })
            .show();
    }

    private void showSourceDialog(NixStoreLogic.SourceSpec editing) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(12), dp(20), dp(4));

        EditText nameEt = addDialogField(box, "名称", "例如：NUR 或我的软件源", editing != null ? editing.name : "");
        EditText flakeEt = addDialogField(box, "Flake 地址", "github:owner/repo 或 path:/root/lgd-nix",
            editing != null ? editing.flakeUrl : "");
        EditText idxEt = addDialogField(box, "索引 JSON 地址（可选，留空用 nix search 扫描）",
            "https://.../packages.json 或 .json.br", editing != null ? editing.indexUrl : "");
        EditText stripEt = addDialogField(box, "属性前缀剥离（可选，NUR 填 nur.）",
            "留空不剥离", editing != null ? editing.attrStripPrefix : "");

        ScrollView sv = new ScrollView(this);
        sv.addView(box);
        AlertDialog dlg = new AlertDialog.Builder(this)
            .setTitle(editing != null ? "编辑软件源" : "添加自定义 Flake 源")
            .setView(sv)
            .setPositiveButton("保存", null)
            .setNegativeButton("取消", null)
            .create();
        dlg.setOnShowListener(d -> dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String name = nameEt.getText().toString().trim();
            if (name.isEmpty()) {
                Toast.makeText(this, "请输入软件源名称", Toast.LENGTH_SHORT).show();
                return;
            }
            String flakeUrl = NixStoreLogic.normalizeFlakeUrl(flakeEt.getText().toString());
            if (flakeUrl.isEmpty()) {
                Toast.makeText(this, "Flake 地址无效（支持 github:/gitlab:/https:/path:/...，不能含空格或 #）", Toast.LENGTH_LONG).show();
                return;
            }
            String idxRaw = idxEt.getText().toString().trim();
            String idxUrl = idxRaw.isEmpty() ? "" : MirrorLogic.normalizeUrl(idxRaw);
            if (!idxRaw.isEmpty() && idxUrl.isEmpty()) {
                Toast.makeText(this, "索引地址无效（仅支持 http:// 或 https://）", Toast.LENGTH_LONG).show();
                return;
            }
            String strip = stripEt.getText().toString().trim();
            List<NixStoreLogic.SourceSpec> list = Distro.getCustomSources(this);
            String id = editing != null ? editing.id : uniqueSourceId(list, name);
            NixStoreLogic.SourceSpec spec = new NixStoreLogic.SourceSpec(
                id, name, NixStoreLogic.SOURCE_TYPE_FLAKE, flakeUrl, idxUrl, strip, false);
            if (editing != null) {
                for (int i = 0; i < list.size(); i++) {
                    if (list.get(i).id.equals(editing.id)) { list.set(i, spec); break; }
                }
            } else {
                list.add(spec);
            }
            Distro.saveCustomSources(this, list);
            sourceSpec = spec;
            sourceId = spec.id;
            dlg.dismiss();
            reloadStateAsync();
        }));
        dlg.show();
    }

    private EditText addDialogField(LinearLayout box, String label, String hint, String value) {
        TextView tv = UiKit.text(this, label, 12f, p.textSecondary, UiKit.SANS_MED);
        tv.setPadding(0, dp(10), 0, dp(2));
        box.addView(tv);
        EditText et = new EditText(this);
        et.setSingleLine(true);
        et.setHint(hint);
        et.setText(value);
        et.setTextSize(13.5f);
        box.addView(et);
        return et;
    }

    private static String uniqueSourceId(List<NixStoreLogic.SourceSpec> list, String name) {
        String base = NixStoreLogic.sanitizeSourceId(name);
        if (base.isEmpty() || NixStoreLogic.DEFAULT_SOURCE_ID.equals(base)) base = "src";
        String cand = base;
        int n = 2;
        while (true) {
            boolean used = NixStoreLogic.DEFAULT_SOURCE_ID.equals(cand);
            for (NixStoreLogic.SourceSpec s : list) if (s.id.equals(cand)) { used = true; break; }
            if (!used) return cand;
            cand = base + "-" + (n++);
        }
    }

    private void showMoreMenu(View anchor) {
        PopupMenu pm = new PopupMenu(this, anchor);
        pm.getMenu().add(0, 1, 0, "刷新源并更新锁定版本");
        pm.getMenu().add(0, 3, 1, "镜像源与二进制缓存");
        pm.getMenu().add(0, 2, 2, "清理闲置依赖 (GC)");
        pm.setOnMenuItemClickListener(item -> {
            if (item.getItemId() == 1) startRefreshSource();
            else if (item.getItemId() == 2) confirmGc();
            else if (item.getItemId() == 3) startActivity(new Intent(this, MirrorsActivity.class));
            return true;
        });
        pm.show();
    }

    private void startRefreshSource() {
        runCancellableOp("刷新软件源", true, (cancel, onStatus) ->
            NixStoreRepo.refreshSource(getApplicationContext(), instance, sourceId, cancel, onStatus),
            res -> {
                sourceState = res.source;
                indexedCount = res.packageCount;
                updateHeaderMeta();
                applyFilterNow();
                String note = res.reusedNixpkgs ? "（已复用共享 nixpkgs）" : "";
                Toast.makeText(this, "已更新至 " + res.source.shortRev() + "，共 "
                    + String.format(Locale.US, "%,d", res.packageCount) + " 个包" + note, Toast.LENGTH_SHORT).show();
            });
    }

    private void confirmGc() {
        new AlertDialog.Builder(this)
            .setTitle("清理闲置依赖？")
            .setMessage("将执行 nix-collect-garbage -d，删除旧的 profile 代次及未被任何实例引用的共享包。")
            .setPositiveButton("开始清理", (d, w) -> runCancellableOp("清理闲置依赖", false, (cancel, onStatus) -> {
                Distro.collectGarbage(getApplicationContext(), (msg, pct) -> onStatus.accept(msg));
                return null;
            }, unused -> Toast.makeText(this, "垃圾回收完成", Toast.LENGTH_SHORT).show()))
            .setNegativeButton("取消", null)
            .show();
    }

    private void showAddWhitelistDialog() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(12), dp(20), dp(4));
        EditText et = new EditText(this);
        et.setSingleLine(true);
        et.setHint("输入包属性名，例如 vscode 或 unrar");
        box.addView(et);
        new AlertDialog.Builder(this)
            .setTitle("添加到构建白名单")
            .setView(box)
            .setPositiveButton("添加", (d, w) -> {
                String attr = et.getText() != null ? et.getText().toString().trim() : "";
                if (!NixStoreLogic.isValidAttr(attr)) {
                    Toast.makeText(this, "属性名格式无效", Toast.LENGTH_SHORT).show();
                    return;
                }
                setWhitelisted(attr, true);
            })
            .setNegativeButton("取消", null)
            .show();
    }

    private void setWhitelisted(String attr, boolean allow) {
        if (allow) whitelist.add(attr);
        else whitelist.remove(attr);
        Distro.setBuildWhitelist(this, whitelist);
        whitelistList = new ArrayList<>(whitelist);
        updateTabs();
        if (activeTab == TAB_WHITELIST) applyFilterNow();
        else adapter.notifyDataSetChanged();
    }

    private void showPackageDialog(NixStoreLogic.PkgRow row) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(10), dp(20), dp(4));

        String meta = (row.pname.isEmpty() ? row.attr : row.pname)
            + (row.version.isEmpty() ? "" : (" " + row.version))
            + " · " + sourceId + " @ " + sourceState.shortRev()
            + (row.unfree ? " · 非自由 (unfree)" : "");
        box.addView(UiKit.text(this, meta, 12.5f, p.textSecondary, UiKit.SANS_MED));
        if (!row.description.isEmpty()) {
            TextView dv = UiKit.text(this, row.description, 13.5f, p.textPrimary, UiKit.SANS);
            dv.setPadding(0, dp(8), 0, 0);
            box.addView(dv);
        }

        LinearLayout probeRow = new LinearLayout(this);
        probeRow.setOrientation(LinearLayout.HORIZONTAL);
        probeRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams prlp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        prlp.topMargin = dp(12);
        ProgressBar pb = new ProgressBar(this, null, android.R.attr.progressBarStyleSmall);
        probeRow.addView(pb);
        TextView probeMsg = UiKit.text(this, "准备检测二进制缓存...", 13f, p.textSecondary, UiKit.SANS);
        probeMsg.setPadding(dp(8), 0, 0, 0);
        probeRow.addView(probeMsg, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        box.addView(probeRow, prlp);

        TextView preview = UiKit.text(this, "", 11.5f, p.textSecondary, Typeface.MONOSPACE);
        preview.setBackground(UiKit.roundRect(this, p.surfaceMuted, 10f));
        preview.setPadding(dp(10), dp(8), dp(10), dp(8));
        preview.setVisibility(View.GONE);
        LinearLayout.LayoutParams pvlp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        pvlp.topMargin = dp(8);
        box.addView(preview, pvlp);

        CheckBox wlCb = new CheckBox(this);
        wlCb.setText("允许此包本地构建/修补（加入白名单）");
        wlCb.setChecked(whitelist.contains(row.attr));
        LinearLayout.LayoutParams wlp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        wlp.topMargin = dp(10);
        box.addView(wlCb, wlp);

        ScrollView sv = new ScrollView(this);
        sv.addView(box);

        AlertDialog dlg = new AlertDialog.Builder(this)
            .setTitle(row.attr)
            .setView(sv)
            .setPositiveButton("安装", null)
            .setNeutralButton("重新检测", null)
            .setNegativeButton("关闭", null)
            .create();
        dlg.show();

        Button posBtn = dlg.getButton(AlertDialog.BUTTON_POSITIVE);
        Button neuBtn = dlg.getButton(AlertDialog.BUTTON_NEUTRAL);
        posBtn.setEnabled(false);

        final Distro.CancelToken[] probeTok = { null };
        final NixStoreLogic.DryRunPlan[] curPlan = { null };
        final boolean[] curAllowUnfree = { false };
        final NixStoreLogic.InstalledPkg existing = installedByAttr.get(row.attr);

        Runnable syncButtons = () -> {
            NixStoreLogic.DryRunPlan plan = curPlan[0];
            boolean inWl = whitelist.contains(row.attr);
            preview.setVisibility(View.GONE);
            if (plan == null) {
                probeMsg.setPadding(dp(8), 0, 0, 0);
                posBtn.setEnabled(false);
                posBtn.setText("安装");
                neuBtn.setVisibility(View.GONE);
                return;
            }
            pb.setVisibility(View.GONE);
            probeMsg.setPadding(0, 0, 0, 0);
            neuBtn.setVisibility(View.VISIBLE);
            String skippedNote = plan.skippedCaches.isEmpty() ? ""
                : ("\n（已跳过不可达缓存：" + TextUtils.join(", ", plan.skippedCaches) + "）");
            if (plan.unfreeBlocked) {
                probeMsg.setTextColor(p.danger);
                probeMsg.setText("该包属于非自由软件 (unfree)，Nix 默认拒绝求值。点击「允许 unfree 检测」查看缓存与构建需求。");
                posBtn.setEnabled(false);
                posBtn.setText("需允许 unfree");
                neuBtn.setText("允许 unfree 检测");
            } else if (!plan.error.isEmpty()) {
                probeMsg.setTextColor(p.danger);
                probeMsg.setText("检测失败：" + plan.error + skippedNote);
                posBtn.setEnabled(false);
                posBtn.setText("不可安装");
                neuBtn.setText("重新检测");
            } else if (plan.isCacheHit()) {
                probeMsg.setTextColor(p.greenPillText);
                String fb = plan.usedFallback ? "（含兜底缓存）" : "";
                if (plan.isAlreadyInStore()) {
                    probeMsg.setText("所有依赖已在共享 /nix 存储中（无需下载，零编译）");
                } else {
                    String sz = plan.fetchSummary.isEmpty() ? "" : ("：" + plan.fetchSummary);
                    probeMsg.setText("二进制缓存 100% 命中，需下载 " + plan.toFetch.size() + " 个包" + sz + fb + skippedNote);
                }
                boolean sameRev = existing != null && existing.isManaged()
                    && sourceId.equals(existing.sourceId) && sourceState.rev.equals(existing.rev);
                if (sameRev && plan.isAlreadyInStore()) {
                    posBtn.setEnabled(false);
                    posBtn.setText("已安装");
                } else if (existing != null) {
                    posBtn.setEnabled(true);
                    posBtn.setText("更新安装");
                } else {
                    posBtn.setEnabled(true);
                    posBtn.setText(plan.isAlreadyInStore() ? "安装（已缓存）" : "安装");
                }
                neuBtn.setText(existing != null ? "卸载" : "重新检测");
            } else {
                probeMsg.setTextColor(p.danger);
                String fetchPart = plan.toFetch.isEmpty() ? ""
                    : ("，另需下载 " + plan.toFetch.size() + " 个包"
                        + (plan.fetchSummary.isEmpty() ? "" : ("（" + plan.fetchSummary + "）")));
                probeMsg.setText("缓存未完全命中：需要本地构建 " + plan.toBuild.size() + " 个 derivation" + fetchPart
                    + (inWl ? "。\n已在白名单内，点击下方按钮可查看完整清单并确认构建。"
                        : "。\n当前强制 --max-jobs 0 禁止本地构建；勾选下方白名单后可确认放行。")
                    + skippedNote);
                StringBuilder pv = new StringBuilder();
                int show = Math.min(5, plan.toBuild.size());
                for (int i = 0; i < show; i++) {
                    if (i > 0) pv.append('\n');
                    pv.append("• ").append(NixStoreLogic.drvDisplayName(plan.toBuild.get(i)));
                }
                if (plan.toBuild.size() > show) pv.append("\n… 另有 ").append(plan.toBuild.size() - show).append(" 项");
                preview.setText(pv.toString());
                preview.setVisibility(View.VISIBLE);
                posBtn.setEnabled(inWl);
                posBtn.setText(inWl ? ("本地构建 (" + plan.toBuild.size() + ")") : "需本地构建");
                neuBtn.setText("重新检测");
            }
        };

        Consumer<Boolean> startProbe = allowUnfree -> {
            if (probeTok[0] != null) probeTok[0].cancel();
            Distro.CancelToken tok = new Distro.CancelToken();
            probeTok[0] = tok;
            curPlan[0] = null;
            curAllowUnfree[0] = allowUnfree;
            pb.setVisibility(View.VISIBLE);
            probeMsg.setTextColor(p.textSecondary);
            probeMsg.setText(allowUnfree ? "正在以 unfree 检测缓存..." : "正在检测二进制缓存...");
            syncButtons.run();
            Context app = getApplicationContext();
            NixStoreLogic.SourceState st = sourceState;
            runBg("ProbePkg", () -> {
                try {
                    NixStoreLogic.DryRunPlan plan = NixStoreRepo.probePackage(
                        app, instance, st, row.attr, allowUnfree, tok,
                        msg -> main.post(() -> {
                            if (dlg.isShowing() && probeTok[0] == tok && curPlan[0] == null) probeMsg.setText(msg);
                        }));
                    main.post(() -> {
                        if (!dlg.isShowing() || probeTok[0] != tok) return;
                        curPlan[0] = plan;
                        syncButtons.run();
                    });
                } catch (Distro.CancelledException ignored) {
                } catch (Throwable t) {
                    main.post(() -> {
                        if (!dlg.isShowing() || probeTok[0] != tok) return;
                        curPlan[0] = new NixStoreLogic.DryRunPlan(
                            Collections.emptyList(), Collections.emptyList(), Collections.emptyList(),
                            "", false, t.getMessage(), false);
                        syncButtons.run();
                    });
                }
            });
        };

        wlCb.setOnCheckedChangeListener((b, checked) -> {
            setWhitelisted(row.attr, checked);
            syncButtons.run();
        });

        posBtn.setOnClickListener(v -> {
            NixStoreLogic.DryRunPlan plan = curPlan[0];
            if (plan == null) return;
            if (plan.isCacheHit()) {
                dlg.dismiss();
                startInstall(row.attr, false, curAllowUnfree[0], !plan.usedFallback, !plan.skippedCaches.isEmpty());
            } else if (!plan.toBuild.isEmpty() && whitelist.contains(row.attr)) {
                confirmLocalBuild(row.attr, plan, curAllowUnfree[0], dlg);
            }
        });

        neuBtn.setOnClickListener(v -> {
            NixStoreLogic.DryRunPlan plan = curPlan[0];
            if (plan != null && plan.unfreeBlocked) {
                startProbe.accept(true);
            } else if (plan != null && plan.isCacheHit() && existing != null) {
                dlg.dismiss();
                confirmRemove(existing);
            } else {
                startProbe.accept(curAllowUnfree[0]);
            }
        });

        dlg.setOnDismissListener(d -> {
            if (probeTok[0] != null) probeTok[0].cancel();
        });

        if (row.unfree && !whitelist.contains(row.attr)) {
            curPlan[0] = new NixStoreLogic.DryRunPlan(
                Collections.emptyList(), Collections.emptyList(), Collections.emptyList(),
                "", true, "", false);
            syncButtons.run();
        } else {
            startProbe.accept(row.unfree || whitelist.contains(row.attr));
        }
    }

    private void confirmLocalBuild(String attr, NixStoreLogic.DryRunPlan plan,
                                   boolean allowUnfree, AlertDialog parentDlg) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(10), dp(20), dp(4));

        String header = "将使用 --max-jobs 1 在本机构建 " + plan.toBuild.size() + " 个 derivation"
            + (plan.toFetch.isEmpty() ? "" : ("，并下载 " + plan.toFetch.size() + " 个包"
                + (plan.fetchSummary.isEmpty() ? "" : ("（" + plan.fetchSummary + "）"))))
            + (allowUnfree ? "。\n同时启用 NIXPKGS_ALLOW_UNFREE=1 --impure。" : "。")
            + (plan.skippedCaches.isEmpty() ? ""
                : ("\n注意：以下缓存不可达已跳过（开启代理后可能可命中缓存）：" + TextUtils.join(", ", plan.skippedCaches) + "。"))
            + "\n请确认仅为预期内的解包修补，避免在手机上长时间编译大型依赖：";
        box.addView(UiKit.text(this, header, 13f, p.textSecondary, UiKit.SANS));

        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < plan.toBuild.size(); i++) {
            if (i > 0) sb.append('\n');
            sb.append(i + 1).append(". ").append(NixStoreLogic.drvDisplayName(plan.toBuild.get(i)));
        }
        TextView listTv = UiKit.text(this, sb.toString(), 11.5f, p.textPrimary, Typeface.MONOSPACE);
        listTv.setPadding(dp(10), dp(8), dp(10), dp(8));
        ScrollView sv = new ScrollView(this);
        sv.setBackground(UiKit.roundRect(this, p.surfaceMuted, 10f));
        sv.addView(listTv);
        int listH = plan.toBuild.size() <= 8 ? ViewGroup.LayoutParams.WRAP_CONTENT : dp(240);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, listH);
        slp.topMargin = dp(10);
        box.addView(sv, slp);

        new AlertDialog.Builder(this)
            .setTitle("确认本地构建 " + attr)
            .setView(box)
            .setPositiveButton("确认构建", (d, w) -> {
                if (parentDlg.isShowing()) parentDlg.dismiss();
                startInstall(attr, true, allowUnfree, !plan.usedFallback, !plan.skippedCaches.isEmpty());
            })
            .setNegativeButton("取消", null)
            .show();
    }

    private void startInstall(String attr, boolean allowLocalBuild, boolean allowUnfree,
                              boolean primaryOnly, boolean allowFallback) {
        String title = (allowLocalBuild ? "构建并安装 " : "安装 ") + attr;
        runCancellableOp(title, true, (cancel, onStatus) ->
            NixStoreRepo.installPackage(getApplicationContext(), instance, sourceState, attr,
                allowLocalBuild, allowUnfree, primaryOnly, allowFallback, cancel, onStatus),
            entry -> {
                String note = entry.desktopKeys.isEmpty() ? "" : ("（新增 " + entry.desktopKeys.size() + " 个应用图标）");
                Toast.makeText(this, "已安装 " + entry.attr + note, Toast.LENGTH_SHORT).show();
                reloadStateAsync();
            });
    }

    private void showInstalledInfo(NixStoreLogic.InstalledPkg pkg) {
        StringBuilder sb = new StringBuilder();
        sb.append("属性名：").append(pkg.displayTitle()).append('\n');
        sb.append("来源：").append(pkg.isManaged() ? (pkg.sourceId + " @ " + NixStoreLogic.shortRev(pkg.rev)) : "外部/手动安装").append('\n');
        if (!pkg.profileKey.isEmpty()) sb.append("Profile 键：").append(pkg.profileKey).append('\n');
        if (!pkg.storePath.isEmpty()) sb.append("Store 路径：\n").append(pkg.storePath).append('\n');
        if (!pkg.desktopKeys.isEmpty()) {
            sb.append("桌面入口：").append(TextUtils.join(", ", pkg.desktopKeys));
        }
        new AlertDialog.Builder(this)
            .setTitle(pkg.displayTitle())
            .setMessage(sb.toString().trim())
            .setPositiveButton("关闭", null)
            .setNegativeButton("卸载", (d, w) -> confirmRemove(pkg))
            .show();
    }

    private void confirmRemove(NixStoreLogic.InstalledPkg pkg) {
        new AlertDialog.Builder(this)
            .setTitle("卸载 " + pkg.displayTitle() + "？")
            .setMessage("仅从当前实例「" + instance.name + "」的 profile 中移除，不会影响其他实例。如需释放磁盘空间请在菜单执行垃圾回收。")
            .setPositiveButton("卸载", (d, w) -> runCancellableOp("卸载 " + pkg.displayTitle(), true, (cancel, onStatus) -> {
                NixStoreRepo.removePackage(getApplicationContext(), instance, pkg, cancel, onStatus);
                return null;
            }, unused -> {
                Toast.makeText(this, "已卸载 " + pkg.displayTitle(), Toast.LENGTH_SHORT).show();
                reloadStateAsync();
            }))
            .setNegativeButton("取消", null)
            .show();
    }

    private interface OpBody<T> {
        T run(Distro.CancelToken cancel, Consumer<String> onStatus) throws Exception;
    }

    private <T> void runCancellableOp(String title, boolean cancellable, OpBody<T> body, Consumer<T> onDone) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(22), dp(14), dp(22), dp(6));
        TextView msg = UiKit.text(this, "准备中...", 13.5f, p.textSecondary, UiKit.SANS);
        box.addView(msg);
        ProgressBar pb = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        pb.setIndeterminate(true);
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        plp.topMargin = dp(12);
        box.addView(pb, plp);

        Distro.CancelToken tok = new Distro.CancelToken();
        activeOp.set(tok);
        AlertDialog.Builder b = new AlertDialog.Builder(this)
            .setTitle(title)
            .setView(box)
            .setCancelable(false);
        if (cancellable) b.setNegativeButton("取消", (d, w) -> tok.cancel());
        AlertDialog dlg = b.create();
        dlg.show();

        runBg("StoreOp", () -> {
            try {
                T res = body.run(tok, s -> main.post(() -> {
                    if (dlg.isShowing()) msg.setText(s);
                }));
                main.post(() -> {
                    activeOp.compareAndSet(tok, null);
                    if (dlg.isShowing()) dlg.dismiss();
                    if (!isFinishing() && !isDestroyed() && onDone != null) onDone.accept(res);
                });
            } catch (Distro.CancelledException e) {
                main.post(() -> {
                    activeOp.compareAndSet(tok, null);
                    if (dlg.isShowing()) dlg.dismiss();
                    if (!isFinishing() && !isDestroyed()) Toast.makeText(this, "已取消", Toast.LENGTH_SHORT).show();
                });
            } catch (Throwable t) {
                main.post(() -> {
                    activeOp.compareAndSet(tok, null);
                    if (dlg.isShowing()) dlg.dismiss();
                    if (!isFinishing() && !isDestroyed()) {
                        new AlertDialog.Builder(this)
                            .setTitle("操作失败")
                            .setMessage(t.getMessage())
                            .setPositiveButton("确定", null)
                            .show();
                    }
                });
            }
        });
    }

    /* ======================== ADAPTER ======================== */

    private final class StoreAdapter extends BaseAdapter {
        @Override public int getCount() {
            if (activeTab == TAB_BROWSE) return browseRows.size();
            if (activeTab == TAB_INSTALLED) return installedFiltered.size();
            return whitelistList.size();
        }

        @Override public Object getItem(int pos) {
            if (activeTab == TAB_BROWSE) return browseRows.get(pos);
            if (activeTab == TAB_INSTALLED) return installedFiltered.get(pos);
            return whitelistList.get(pos);
        }

        @Override public long getItemId(int pos) { return pos; }

        @Override public View getView(int pos, View convertView, ViewGroup parent) {
            if (activeTab == TAB_BROWSE) return bindBrowse(browseRows.get(pos));
            if (activeTab == TAB_INSTALLED) return bindInstalled(installedFiltered.get(pos));
            return bindWhitelist(whitelistList.get(pos));
        }

        private LinearLayout cardWrapper() {
            LinearLayout wrap = new LinearLayout(StoreActivity.this);
            wrap.setOrientation(LinearLayout.VERTICAL);
            wrap.setPadding(0, dp(3), 0, dp(3));
            return wrap;
        }

        private LinearLayout cardBody() {
            LinearLayout card = new LinearLayout(StoreActivity.this);
            card.setOrientation(LinearLayout.HORIZONTAL);
            card.setGravity(Gravity.CENTER_VERTICAL);
            card.setBackground(UiKit.rippleRound(StoreActivity.this, p.surface, p.surfacePressed, 14f));
            card.setPadding(dp(14), dp(11), dp(12), dp(11));
            return card;
        }

        private View bindBrowse(NixStoreLogic.PkgRow row) {
            LinearLayout wrap = cardWrapper();
            LinearLayout card = cardBody();
            LinearLayout col = new LinearLayout(StoreActivity.this);
            col.setOrientation(LinearLayout.VERTICAL);

            LinearLayout top = new LinearLayout(StoreActivity.this);
            top.setOrientation(LinearLayout.HORIZONTAL);
            top.setGravity(Gravity.CENTER_VERTICAL);
            TextView name = UiKit.text(StoreActivity.this, row.attr, 14.5f, p.textPrimary, UiKit.SANS_MED);
            UiKit.ellipsizeSingle(name);
            top.addView(name, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            if (!row.version.isEmpty()) {
                TextView ver = UiKit.text(StoreActivity.this, row.version, 11.5f, p.textTertiary, UiKit.SANS);
                UiKit.ellipsizeSingle(ver);
                ver.setMaxWidth(dp(96));
                top.addView(ver, UiKit.lpWrap(StoreActivity.this, 6, 0, 0, 0));
            }
            if (row.unfree) {
                top.addView(UiKit.pill(StoreActivity.this, "unfree", p.dangerSoft, p.danger, 0, 18, 10f, 999f),
                    UiKit.lpWrap(StoreActivity.this, 6, 0, 0, 0));
            }
            if (whitelist.contains(row.attr)) {
                top.addView(UiKit.pill(StoreActivity.this, "白名单", p.accentSoft, p.accentText, 0, 18, 10f, 999f),
                    UiKit.lpWrap(StoreActivity.this, 6, 0, 0, 0));
            }
            if (installedByAttr.containsKey(row.attr)) {
                top.addView(UiKit.pill(StoreActivity.this, "已装", p.greenPill, p.greenPillText, 0, 18, 10f, 999f),
                    UiKit.lpWrap(StoreActivity.this, 6, 0, 0, 0));
            }
            col.addView(top);

            if (!row.description.isEmpty()) {
                TextView desc = UiKit.text(StoreActivity.this, row.description, 12.5f, p.textSecondary, UiKit.SANS);
                desc.setMaxLines(2);
                desc.setEllipsize(TextUtils.TruncateAt.END);
                desc.setPadding(0, dp(3), 0, 0);
                col.addView(desc);
            }
            card.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            card.setOnClickListener(v -> showPackageDialog(row));
            wrap.addView(card, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            return wrap;
        }

        private View bindInstalled(NixStoreLogic.InstalledPkg pkg) {
            LinearLayout wrap = cardWrapper();
            LinearLayout card = cardBody();
            LinearLayout col = new LinearLayout(StoreActivity.this);
            col.setOrientation(LinearLayout.VERTICAL);

            LinearLayout top = new LinearLayout(StoreActivity.this);
            top.setOrientation(LinearLayout.HORIZONTAL);
            top.setGravity(Gravity.CENTER_VERTICAL);
            TextView name = UiKit.text(StoreActivity.this, pkg.displayTitle(), 14.5f, p.textPrimary, UiKit.SANS_MED);
            UiKit.ellipsizeSingle(name);
            top.addView(name, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            String badge = pkg.isManaged() ? NixStoreLogic.shortRev(pkg.rev) : "外部";
            top.addView(UiKit.pill(StoreActivity.this, badge,
                    pkg.isManaged() ? p.greenPill : p.surfaceMuted,
                    pkg.isManaged() ? p.greenPillText : p.textSecondary, 0, 18, 10f, 999f),
                UiKit.lpWrap(StoreActivity.this, 6, 0, 0, 0));
            col.addView(top);

            String sub = NixStoreLogic.storePathDisplayName(pkg.storePath);
            if (!pkg.desktopKeys.isEmpty()) sub += " · " + pkg.desktopKeys.size() + " 个应用";
            TextView subTv = UiKit.text(StoreActivity.this, sub, 12f, p.textSecondary, UiKit.SANS);
            UiKit.ellipsizeSingle(subTv);
            subTv.setPadding(0, dp(3), 0, 0);
            col.addView(subTv);

            card.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            TextView rm = UiKit.text(StoreActivity.this, "卸载", 12.5f, p.danger, UiKit.SANS_MED);
            rm.setBackground(UiKit.rippleRound(StoreActivity.this, p.dangerSoft, p.surfacePressed, 999f));
            rm.setPadding(dp(12), dp(6), dp(12), dp(6));
            rm.setClickable(true);
            rm.setOnClickListener(v -> confirmRemove(pkg));
            card.addView(rm, UiKit.lpWrap(StoreActivity.this, 8, 0, 0, 0));
            card.setOnClickListener(v -> showInstalledInfo(pkg));
            wrap.addView(card, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            return wrap;
        }

        private View bindWhitelist(String attr) {
            LinearLayout wrap = cardWrapper();
            LinearLayout card = cardBody();
            TextView tv = UiKit.text(StoreActivity.this, attr, 14.5f, p.textPrimary, Typeface.MONOSPACE);
            UiKit.ellipsizeSingle(tv);
            card.addView(tv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            TextView rm = UiKit.text(StoreActivity.this, "移除", 12.5f, p.danger, UiKit.SANS_MED);
            rm.setBackground(UiKit.rippleRound(StoreActivity.this, p.dangerSoft, p.surfacePressed, 999f));
            rm.setPadding(dp(12), dp(6), dp(12), dp(6));
            rm.setClickable(true);
            rm.setOnClickListener(v -> setWhitelisted(attr, false));
            card.addView(rm, UiKit.lpWrap(StoreActivity.this, 8, 0, 0, 0));
            wrap.addView(card, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            return wrap;
        }
    }

    private int sidePad() {
        int swPx = getResources().getDisplayMetrics().widthPixels;
        int maxPx = UiKit.maxContentWidthPx(this, true);
        return dp(16) + Math.max(0, (swPx - maxPx) / 2);
    }

    private int dp(float v) { return UiKit.dp(this, v); }

    private static void runBg(String name, Runnable r) {
        Thread t = new Thread(r, name);
        t.setDaemon(true);
        t.start();
    }
}
