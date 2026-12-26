package today.honkai.oronix.store;

import android.content.Context;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Color;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.PopupMenu;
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
import today.honkai.oronix.I18n;
import today.honkai.oronix.R;
import today.honkai.oronix.S;
import today.honkai.oronix.core.HttpClient;
import today.honkai.oronix.core.MirrorLogic;
import today.honkai.oronix.core.PrefsStore;
import today.honkai.oronix.distro.Instance;
import today.honkai.oronix.distro.InstanceStore;
import today.honkai.oronix.distro.SharedNixStore;
import today.honkai.oronix.ui.AsyncActionRunner;
import today.honkai.oronix.ui.MirrorsActivity;
import today.honkai.oronix.ui.OronixActivity;
import today.honkai.oronix.ui.UiKit;

/** Thin Nix GUI store: zero-wait curated catalog, direct-attr probe, TSV search, batch updates & whitelist. */
public final class StoreActivity extends OronixActivity {
    static final String EXTRA_INSTANCE_ID = "instance_id";

    private static final int TAB_BROWSE = StoreListAdapter.TAB_BROWSE;
    private static final int TAB_INSTALLED = StoreListAdapter.TAB_INSTALLED;
    private static final int TAB_WHITELIST = StoreListAdapter.TAB_WHITELIST;
    private static final int SEARCH_LIMIT = 200;

    interface OpBody<T> {
        T run(HttpClient.CancelToken cancel, Consumer<String> onStatus) throws Exception;
    }

    private final Handler main = new Handler(Looper.getMainLooper());
    private final AtomicInteger loadGen = new AtomicInteger();
    private final AtomicInteger searchGen = new AtomicInteger();
    private final AtomicReference<HttpClient.CancelToken> activeOp = new AtomicReference<>();

    private String instanceId;
    private Instance instance;
    private String sourceId = NixStoreLogic.DEFAULT_SOURCE_ID;
    private NixStoreLogic.SourceSpec sourceSpec = NixStoreLogic.SourceSpec.nixosUnstable();
    private NixStoreLogic.SourceState sourceState;
    private boolean firstResume = true;
    private boolean stateLoaded;
    private boolean batchUpdateActive;
    private int indexedCount = -1;
    private int activeTab = TAB_BROWSE;
    private String searchQuery = "";
    private Runnable pendingSearch;

    private StoreFeaturedLogic.Catalog featuredCatalog = StoreFeaturedLogic.Catalog.EMPTY;
    private String selectedCategoryId = StoreFeaturedLogic.CATEGORY_ALL;
    private boolean curatedBrowseMode;
    private List<NixStoreLogic.PkgRow> browseRows = Collections.emptyList();
    private List<StoreFeaturedLogic.FeaturedItem> featuredRows = Collections.emptyList();
    private List<StoreListAdapter.ActionItem> browseActions = Collections.emptyList();
    private List<NixStoreLogic.InstalledPkg> installedAll = Collections.emptyList();
    private List<NixStoreLogic.InstalledPkg> installedFiltered = Collections.emptyList();
    private final Map<String, NixStoreLogic.InstalledPkg> installedByAttr = new HashMap<>();
    private final Map<String, NixStoreLogic.InstalledPkg> installedBySourceAttr = new HashMap<>();
    private Map<String, NixStoreRepo.UpdateInfo> installedUpdates = Collections.emptyMap();
    private NixStoreLogic.UpdateSummary updateSummary = NixStoreLogic.classifyUpdates(Collections.emptyList());
    private Map<String, List<NixStoreLogic.PkgVersion>> installedHistory = Collections.emptyMap();
    private Map<String, String> sourceNames = Collections.emptyMap();
    private final Set<String> whitelist = new TreeSet<>();
    private List<String> whitelistList = Collections.emptyList();

    private LinearLayout topBar;
    private LinearLayout topInner;
    private LinearLayout header;
    private TextView sourceChip;
    private TextView metaLine;
    private final TextView[] tabViews = new TextView[3];
    private LinearLayout searchBar;
    private EditText searchEt;
    private ImageView clearBtn;
    private LinearLayout curatedBanner;
    private HorizontalScrollView categoryScroll;
    private LinearLayout categoryRow;
    private LinearLayout batchUpdateBar;
    private LinearLayout whitelistBar;
    private LinearLayout reclaimBar;
    private TextView statusHint;
    private LinearLayout emptyBox;
    private ListView listView;
    private StoreListAdapter adapter;
    private int insetLeft, insetTop, insetRight, insetBottom;
    private int uninstalledThisSession;
    private boolean reclaimBarDismissed;

    private final StorePackageDialog.Host dialogHost = new StorePackageDialog.Host() {
        @Override public StoreActivity activity() { return StoreActivity.this; }
        @Override public UiKit.Palette palette() { return p; }
        @Override public Handler mainHandler() { return main; }
        @Override public Instance instance() { return instance; }
        @Override public String instanceId() { return instanceId; }
        @Override public NixStoreLogic.SourceSpec sourceSpec() { return sourceSpec; }
        @Override public NixStoreLogic.SourceState sourceState() { return sourceState; }
        @Override public int indexedCount() { return indexedCount; }
        @Override public boolean isWhitelisted(String attr) { return whitelist.contains(attr); }
        @Override public void setWhitelisted(String attr, boolean allow) { StoreActivity.this.setWhitelisted(attr, allow); }
        @Override public NixStoreLogic.InstalledPkg findInstalled(String attr) { return installedByAttr.get(attr); }
        @Override public NixStoreRepo.UpdateInfo findUpdate(String profileKey) { return installedUpdates.get(profileKey); }
        @Override public List<NixStoreLogic.PkgVersion> findHistory(String profileKey) { return installedHistory.get(profileKey); }
        @Override public void startRefreshSource() { StoreActivity.this.startRefreshSource(); }
        @Override public void confirmRemove(NixStoreLogic.InstalledPkg pkg) { StoreActivity.this.confirmRemove(pkg); }
        @Override public void reloadStateAsync() { StoreActivity.this.reloadStateAsync(); }
        @Override public <T> void runCancellableOp(String title, boolean cancellable, OpBody<T> body, Consumer<T> onDone) {
            StoreActivity.this.runCancellableOp(title, cancellable, body, onDone, null);
        }
        @Override public <T> void runCancellableOp(String title, boolean cancellable, OpBody<T> body,
                                                   Consumer<T> onDone, Consumer<Throwable> onError) {
            StoreActivity.this.runCancellableOp(title, cancellable, body, onDone, onError);
        }
    };

    public static void open(Context ctx, String instId) {
        Intent i = new Intent(ctx, StoreActivity.class);
        i.putExtra(EXTRA_INSTANCE_ID, instId);
        ctx.startActivity(i);
    }

    @Override
    protected boolean tracksWaylandForeground() {
        return false;
    }

    @Override
    protected boolean canAutoRecreate() {
        return activeOp.get() == null && !batchUpdateActive && !hasActiveProgress();
    }

    @Override
    protected void onOronixConfigurationChanged(Configuration newConfig) {
        applyLayoutPadding();
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        instanceId = getIntent() != null ? getIntent().getStringExtra(EXTRA_INSTANCE_ID) : null;
        instance = InstanceStore.find(this, instanceId);
        if (instance == null) {
            Toast.makeText(this, I18n.t(S.common_instance_not_found), Toast.LENGTH_SHORT).show();
            finish();
            return;
        }
        SharedNixStore.sharedNixDir(this);
        sourceSpec = NixStoreRepo.findSource(this, StorePrefs.getLastStoreSource(this));
        sourceId = sourceSpec.id;
        sourceState = NixStoreRepo.loadSource(this, sourceId);
        whitelist.addAll(StorePrefs.getBuildWhitelist(this));

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(p.bg);

        /* Top bar */
        topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);

        topInner = new LinearLayout(this);
        topInner.setOrientation(LinearLayout.HORIZONTAL);
        topInner.setGravity(Gravity.CENTER_VERTICAL);

        ImageView backBtn = UiKit.iconButton(this, p, R.drawable.ic_back, p.textPrimary, I18n.t(S.common_back));
        backBtn.setOnClickListener(v -> finish());
        topInner.addView(backBtn);

        LinearLayout titleBox = new LinearLayout(this);
        titleBox.setOrientation(LinearLayout.VERTICAL);
        TextView title = UiKit.text(this, I18n.t(S.store_title), 19f, p.textPrimary, UiKit.SANS_BOLD);
        TextView sub = UiKit.text(this, instance.name, 12f, p.textSecondary, UiKit.SANS);
        UiKit.ellipsizeSingle(title);
        UiKit.ellipsizeSingle(sub);
        titleBox.addView(title);
        titleBox.addView(sub);
        LinearLayout.LayoutParams ttlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        ttlp.setMarginStart(dp(6));
        topInner.addView(titleBox, ttlp);

        ImageView refreshBtn = UiKit.iconButton(this, p, R.drawable.ic_refresh, p.textPrimary, I18n.t(S.store_refresh_source_cd));
        refreshBtn.setOnClickListener(v -> startRefreshSource());
        ImageView moreBtn = UiKit.iconButton(this, p, R.drawable.ic_more, p.textPrimary, I18n.t(S.cfg_more));
        moreBtn.setOnClickListener(this::showMoreMenu);
        topInner.addView(refreshBtn);
        topInner.addView(moreBtn, UiKit.lpWrap(this, 2, 0, 0, 0));
        topBar.addView(topInner, UiKit.lpMatchWrap(this, 0, 0));
        root.addView(topBar, UiKit.lpMatchWrap(this, 0, 0));

        /* Controls column */
        header = new LinearLayout(this);
        header.setOrientation(LinearLayout.VERTICAL);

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
        metaLine.setPadding(dp(4), dp(4), dp(4), dp(4));
        metaLine.setBackground(UiKit.rippleRound(this, Color.TRANSPARENT, p.surfacePressed, 8f));
        metaLine.setClickable(true);
        metaLine.setOnClickListener(v -> StorePackageDialog.showSourceHistoryDialog(dialogHost));
        LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        mlp.setMarginStart(dp(6));
        srcRow.addView(metaLine, mlp);
        header.addView(srcRow, UiKit.lpMatchWrap(this, 0, 0));

        /* 3-tab bar */
        LinearLayout tabs = new LinearLayout(this);
        tabs.setOrientation(LinearLayout.HORIZONTAL);
        tabs.setBackground(UiKit.roundRect(this, p.surfaceMuted, 14f));
        tabs.setPadding(dp(3), dp(3), dp(3), dp(3));
        String[] labels = { I18n.t(S.store_tab_browse), I18n.t(S.store_tab_installed), I18n.t(S.store_tab_whitelist) };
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
        header.addView(tabs, UiKit.lpMatchWrap(this, 10, 0));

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
        searchEt.setHint(I18n.t(S.store_search_hint));
        searchEt.setHintTextColor(p.textTertiary);
        searchEt.setTextColor(p.textPrimary);
        searchEt.setTextSize(14f);
        searchEt.setTypeface(UiKit.SANS);
        searchEt.setPadding(dp(10), dp(6), dp(6), dp(6));
        UiKit.watchText(searchEt, s -> {
            searchQuery = s.trim();
            clearBtn.setVisibility(searchQuery.isEmpty() ? View.GONE : View.VISIBLE);
            scheduleQuery();
        });
        searchBar.addView(searchEt, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        clearBtn = UiKit.iconButton(this, p, R.drawable.ic_close, p.textTertiary, I18n.t(S.store_clear_search_cd));
        clearBtn.setLayoutParams(new LinearLayout.LayoutParams(dp(34), dp(34)));
        clearBtn.setPadding(dp(8), dp(8), dp(8), dp(8));
        clearBtn.setVisibility(View.GONE);
        clearBtn.setOnClickListener(v -> searchEt.setText(""));
        searchBar.addView(clearBtn);
        header.addView(searchBar, UiKit.lpMatchWrap(this, 10, 0));

        /* Compact curated catalog banner (when browsing curated catalog without full TSV index) */
        curatedBanner = new LinearLayout(this);
        curatedBanner.setOrientation(LinearLayout.HORIZONTAL);
        curatedBanner.setGravity(Gravity.CENTER_VERTICAL);
        curatedBanner.setBackground(UiKit.rippleRound(this, p.accentSoft, p.accentPressed, 12f));
        curatedBanner.setPadding(dp(12), dp(8), dp(8), dp(8));
        curatedBanner.setClickable(true);
        curatedBanner.setFocusable(true);
        curatedBanner.setOnClickListener(v -> startRefreshSource());
        ImageView cbIcon = new ImageView(this);
        cbIcon.setImageResource(R.drawable.ic_download);
        cbIcon.setImageTintList(ColorStateList.valueOf(p.accentText));
        LinearLayout.LayoutParams cbIlp = new LinearLayout.LayoutParams(dp(15), dp(15));
        cbIlp.setMarginEnd(dp(8));
        curatedBanner.addView(cbIcon, cbIlp);
        TextView cbText = UiKit.text(this, I18n.t(S.store_curated_banner), 12f, p.accentText, UiKit.SANS_MED);
        UiKit.ellipsizeSingle(cbText);
        curatedBanner.addView(cbText, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        curatedBanner.addView(UiKit.chevron(this, p), UiKit.lpWrap(this, 4, 0, 0, 0));
        curatedBanner.setVisibility(View.GONE);
        header.addView(curatedBanner, UiKit.lpMatchWrap(this, 8, 0));

        /* Horizontal category filter chips for curated catalog */
        categoryScroll = new HorizontalScrollView(this);
        categoryScroll.setHorizontalScrollBarEnabled(false);
        categoryScroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        categoryRow = new LinearLayout(this);
        categoryRow.setOrientation(LinearLayout.HORIZONTAL);
        categoryRow.setGravity(Gravity.CENTER_VERTICAL);
        categoryScroll.addView(categoryRow, new ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        categoryScroll.setVisibility(View.GONE);
        header.addView(categoryScroll, UiKit.lpMatchWrap(this, 8, 0));

        /* Batch "Update All (N)" banner for Installed tab */
        batchUpdateBar = new LinearLayout(this);
        batchUpdateBar.setOrientation(LinearLayout.HORIZONTAL);
        batchUpdateBar.setGravity(Gravity.CENTER_VERTICAL);
        batchUpdateBar.setBackground(UiKit.roundRectStroke(this, p.surface, p.stroke, 0.8f, 14f));
        batchUpdateBar.setPadding(dp(14), dp(10), dp(10), dp(10));
        batchUpdateBar.setVisibility(View.GONE);
        header.addView(batchUpdateBar, UiKit.lpMatchWrap(this, 8, 0));

        /* Whitelist bar */
        whitelistBar = new LinearLayout(this);
        whitelistBar.setOrientation(LinearLayout.HORIZONTAL);
        whitelistBar.setGravity(Gravity.CENTER_VERTICAL);
        whitelistBar.setBackground(UiKit.roundRect(this, p.surface, 14f));
        whitelistBar.setPadding(dp(14), dp(10), dp(10), dp(10));
        TextView wlDesc = UiKit.text(this, I18n.t(S.store_whitelist_desc), 12f, p.textSecondary, UiKit.SANS);
        whitelistBar.addView(wlDesc, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout addWlBtn = UiKit.tonalButton(this, I18n.t(S.common_add), R.drawable.ic_add, p.accentSoft, p.accentText, p.accentPressed);
        addWlBtn.setOnClickListener(v -> StorePackageDialog.showAddWhitelistDialog(dialogHost));
        whitelistBar.addView(addWlBtn, UiKit.lpWrap(this, 8, 0, 0, 0));
        whitelistBar.setVisibility(View.GONE);
        header.addView(whitelistBar, UiKit.lpMatchWrap(this, 10, 0));

        statusHint = UiKit.text(this, "", 12f, p.textTertiary, UiKit.SANS);
        LinearLayout.LayoutParams hlp = UiKit.lpMatchWrap(this, 6, 0);
        hlp.setMarginStart(dp(4));
        statusHint.setVisibility(View.GONE);
        header.addView(statusHint, hlp);

        reclaimBar = NixGcHelper.createUninstallReclaimBar(this, p);
        header.addView(reclaimBar, UiKit.lpMatchWrap(this, 8, 2));

        root.addView(header, UiKit.lpMatchWrap(this, 0, 0));

        /* Empty state & ListView */
        emptyBox = new LinearLayout(this);
        emptyBox.setOrientation(LinearLayout.VERTICAL);
        emptyBox.setGravity(Gravity.CENTER_HORIZONTAL);
        root.addView(emptyBox, UiKit.lpMatchWrap(this, 0, 0));

        listView = new ListView(this);
        listView.setDivider(null);
        listView.setDividerHeight(0);
        listView.setClipToPadding(false);
        listView.setSelector(android.R.color.transparent);
        adapter = new StoreListAdapter(this, p, new StoreListAdapter.Callbacks() {
            @Override public void onBrowseClick(NixStoreLogic.PkgRow row) {
                StorePackageDialog.showPackageDialog(dialogHost, row);
            }
            @Override public void onFeaturedClick(StoreFeaturedLogic.FeaturedItem item) {
                openFeaturedItem(item);
            }
            @Override public void onInstalledClick(NixStoreLogic.InstalledPkg pkg) {
                StorePackageDialog.showInstalledInfo(dialogHost, pkg);
            }
            @Override public void onInstalledRemove(NixStoreLogic.InstalledPkg pkg) {
                confirmRemove(pkg);
            }
            @Override public void onWhitelistRemove(String attr) {
                setWhitelisted(attr, false);
            }
        });
        listView.setAdapter(adapter);
        root.addView(listView, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        applyLayoutPadding();
        setContentView(root);
        UiKit.applySystemBarInsets(root, (l, t, r, b) -> {
            insetLeft = l;
            insetTop = t;
            insetRight = r;
            insetBottom = b;
            applyLayoutPadding();
        });

        updateTabs();
        reloadStateAsync();
        triggerSilentFeaturedRefresh();
    }

    private void applyLayoutPadding() {
        int side = sidePad();
        topBar.setPadding(insetLeft, insetTop, insetRight, 0);
        topInner.setPadding(Math.max(dp(4), side - dp(8)), dp(6), Math.max(dp(4), side - dp(8)), dp(6));
        header.setPadding(insetLeft + side, dp(2), insetRight + side, dp(6));
        emptyBox.setPadding(insetLeft + side + dp(8), dp(28), insetRight + side + dp(8), dp(20));
        listView.setPadding(insetLeft + side, dp(2), insetRight + side, insetBottom + dp(20));
    }

    @Override
    protected void onOronixResume() {
        if (firstResume) {
            firstResume = false;
            return;
        }
        if (activeOp.get() == null && !batchUpdateActive) reloadStateAsync();
    }

    @Override
    protected void onDestroy() {
        if (pendingSearch != null) main.removeCallbacks(pendingSearch);
        HttpClient.CancelToken tok = activeOp.getAndSet(null);
        if (tok != null) tok.cancel();
        super.onDestroy();
    }

    private void triggerSilentFeaturedRefresh() {
        Context app = getApplicationContext();
        String proxy = instance != null ? instance.effectiveProxy(app) : "";
        StoreFeaturedStore.refreshIfStaleAsync(app, proxy, updated -> main.post(() -> {
            if (!isAlive() || updated == null || updated.isEmpty()) return;
            featuredCatalog = updated;
            rebuildCategoryChips();
            if (activeTab == TAB_BROWSE && isCuratedSource()) {
                runBrowseSearch();
            }
        }));
    }

    private void reloadStateAsync() {
        int gen = loadGen.incrementAndGet();
        Context app = getApplicationContext();
        Instance inst = this.instance;
        String sid = this.sourceId;
        AsyncActionRunner.runBackground(() -> {
            List<NixStoreLogic.SourceSpec> allSrcs = NixStoreRepo.allSources(app);
            Map<String, String> srcNameMap = new HashMap<>();
            for (NixStoreLogic.SourceSpec s : allSrcs) srcNameMap.put(s.id, s.name);
            NixStoreLogic.SourceSpec spec = NixStoreRepo.findSource(app, sid);
            if (!spec.id.equals(sid)) StorePrefs.setLastStoreSource(app, spec.id);
            NixStoreLogic.SourceState st = NixStoreRepo.loadSource(app, spec.id);
            NixStoreRepo.ensureDefaultSourcePinned(app, st);
            int cnt = NixStoreRepo.countIndexedPackages(app, st);
            StoreFeaturedLogic.Catalog catalog = StoreFeaturedStore.load(app);
            List<NixStoreLogic.InstalledPkg> installed = NixStoreRepo.listInstalled(app, inst);
            Map<String, NixStoreRepo.UpdateInfo> updates = NixStoreRepo.loadInstalledUpdates(app, installed);
            NixStoreLogic.UpdateSummary summary = NixStoreRepo.summarizeUpdates(installed, updates);
            Map<String, List<NixStoreLogic.PkgVersion>> hist = NixStoreRepo.loadProfileHistory(app, inst, installed);
            Set<String> wl = StorePrefs.getBuildWhitelist(app);
            main.post(() -> {
                if (!isAlive() || gen != loadGen.get()) return;
                stateLoaded = true;
                sourceSpec = spec;
                sourceId = spec.id;
                sourceState = st;
                indexedCount = cnt;
                sourceNames = srcNameMap;
                featuredCatalog = catalog;
                installedAll = installed;
                installedUpdates = updates;
                updateSummary = summary;
                installedHistory = hist;
                rebuildInstalledMap();
                whitelist.clear();
                whitelist.addAll(wl);
                whitelistList = new ArrayList<>(whitelist);
                rebuildCategoryChips();
                updateHeaderMeta();
                updateTabs();
                refreshBatchUpdateBar();
                refreshReclaimBar();
                applyFilterNow();
            });
        });
    }

    private void rebuildInstalledMap() {
        installedByAttr.clear();
        installedBySourceAttr.clear();
        for (NixStoreLogic.InstalledPkg pkg : installedAll) {
            if (!pkg.attr.isEmpty()) installedByAttr.putIfAbsent(pkg.attr, pkg);
            if (!pkg.profileKey.isEmpty()) installedByAttr.putIfAbsent(pkg.profileKey, pkg);
            if (pkg.isManaged() && !pkg.attr.isEmpty()) {
                installedBySourceAttr.putIfAbsent(pkg.sourceId + "#" + pkg.attr, pkg);
            }
        }
    }

    private NixStoreLogic.InstalledPkg findInstalledFor(String sid, String attr) {
        if (sid != null && !sid.isEmpty() && attr != null && !attr.isEmpty()) {
            NixStoreLogic.InstalledPkg exact = installedBySourceAttr.get(sid + "#" + attr);
            if (exact != null) return exact;
        }
        NixStoreLogic.InstalledPkg byAttr = installedByAttr.get(attr);
        if (byAttr != null && (!byAttr.isManaged() || sid == null || sid.isEmpty() || sid.equals(byAttr.sourceId))) {
            return byAttr;
        }
        return null;
    }

    private boolean isCuratedSource() {
        return NixStoreLogic.DEFAULT_SOURCE_ID.equals(sourceId);
    }

    private void updateHeaderMeta() {
        String label = sourceSpec != null ? sourceSpec.name : sourceId;
        sourceChip.setText(label + " ▾");
        String rev = sourceState != null ? sourceState.shortRev() : I18n.t(S.nix_rev_unpinned);
        String countPart = indexedCount >= 0
            ? I18n.p(S.source_pkg_short_one, S.source_pkg_short_other, indexedCount, indexedCount)
            : I18n.t(S.source_index_not_fetched);
        String origin = (sourceSpec != null && sourceSpec.isFlake())
            ? sourceSpec.flakeUrl
            : MirrorLogic.displayName(PrefsStore.effectiveMirror(this, instance));
        String histTag = (sourceState != null && !sourceState.history.isEmpty()) ? " ▾" : "";
        metaLine.setText(rev + histTag + " · " + countPart + " · " + origin);
    }

    private void setStatusHintText(String text) {
        String s = text != null ? text : "";
        statusHint.setText(s);
        statusHint.setVisibility(s.isEmpty() ? View.GONE : View.VISIBLE);
    }

    private void rebuildCategoryChips() {
        categoryRow.removeAllViews();
        String sys = NixStoreRepo.currentSystem();
        List<StoreFeaturedLogic.Category> cats = StoreFeaturedLogic.visibleCategories(featuredCatalog, sys);
        boolean selectedValid = StoreFeaturedLogic.CATEGORY_ALL.equals(selectedCategoryId);
        if (!selectedValid) {
            for (StoreFeaturedLogic.Category c : cats) {
                if (c.id.equals(selectedCategoryId)) { selectedValid = true; break; }
            }
            if (!selectedValid) selectedCategoryId = StoreFeaturedLogic.CATEGORY_ALL;
        }
        addCategoryChip(StoreFeaturedLogic.CATEGORY_ALL, I18n.t(S.store_cat_all), true);
        boolean zh = I18n.isChinese();
        for (StoreFeaturedLogic.Category c : cats) {
            addCategoryChip(c.id, c.displayName(zh), false);
        }
    }

    private void addCategoryChip(String catId, String label, boolean first) {
        boolean sel = catId.equals(selectedCategoryId);
        TextView chip = UiKit.text(this, label, 12.5f, sel ? p.accentText : p.textSecondary,
            sel ? UiKit.SANS_MED : UiKit.SANS);
        chip.setBackground(UiKit.rippleRound(this, sel ? p.accentSoft : p.surface,
            sel ? p.accentPressed : p.surfacePressed, 999f));
        chip.setPadding(dp(12), dp(6), dp(12), dp(6));
        chip.setClickable(true);
        chip.setFocusable(true);
        chip.setOnClickListener(v -> {
            if (catId.equals(selectedCategoryId)) return;
            selectedCategoryId = catId;
            rebuildCategoryChips();
            runBrowseSearch();
        });
        categoryRow.addView(chip, UiKit.lpWrap(this, first ? 0 : 6, 0, 0, 0));
    }

    private void syncBrowseChrome() {
        boolean onBrowse = activeTab == TAB_BROWSE;
        boolean showCuratedHome = onBrowse && isCuratedSource() && searchQuery.isEmpty() && !featuredCatalog.isEmpty();
        curatedBanner.setVisibility(showCuratedHome && indexedCount < 0 ? View.VISIBLE : View.GONE);
        categoryScroll.setVisibility(showCuratedHome ? View.VISIBLE : View.GONE);
    }

    private void refreshBatchUpdateBar() {
        batchUpdateBar.removeAllViews();
        if (activeTab != TAB_INSTALLED || updateSummary == null || !updateSummary.hasAnyForward()) {
            batchUpdateBar.setVisibility(View.GONE);
            return;
        }
        int fwd = updateSummary.forwardCount();
        int reb = updateSummary.rebuildCount();
        String msg;
        String btnLabel;
        int btnBg, btnFg, btnRipple;
        boolean rebuildsOnly;
        if (fwd > 0) {
            msg = I18n.p(S.store_batch_banner_updates_one, S.store_batch_banner_updates_other, fwd, fwd);
            if (reb > 0) {
                msg += I18n.p(S.store_batch_banner_plus_rebuilds_one, S.store_batch_banner_plus_rebuilds_other, reb, reb);
            }
            btnLabel = I18n.t(S.store_batch_btn_update_all_n, fwd);
            btnBg = p.accentSoft;
            btnFg = p.accentText;
            btnRipple = p.accentPressed;
            rebuildsOnly = false;
        } else {
            msg = I18n.p(S.store_batch_banner_rebuilds_only_one, S.store_batch_banner_rebuilds_only_other, reb, reb);
            btnLabel = I18n.t(S.store_batch_btn_rebuilds_n, reb);
            btnBg = p.surfaceMuted;
            btnFg = p.textPrimary;
            btnRipple = p.surfacePressed;
            rebuildsOnly = true;
        }
        TextView msgTv = UiKit.text(this, msg, 12.5f, p.textPrimary, UiKit.SANS_MED);
        batchUpdateBar.addView(msgTv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout btn = UiKit.tonalButton(this, btnLabel, 0, btnBg, btnFg, btnRipple);
        btn.setMinimumHeight(dp(34));
        btn.setPadding(dp(12), dp(6), dp(12), dp(6));
        btn.setOnClickListener(v -> startBatchUpdate(rebuildsOnly));
        batchUpdateBar.addView(btn, UiKit.lpWrap(this, 8, 0, 0, 0));
        batchUpdateBar.setVisibility(View.VISIBLE);
    }

    private void startBatchUpdate(boolean rebuildsOnly) {
        if (!isAlive() || activeOp.get() != null || batchUpdateActive) return;
        batchUpdateActive = true;
        StoreBatchUpdateHelper.startBatchUpdate(this, p, instance, updateSummary, rebuildsOnly, () -> {
            batchUpdateActive = false;
            if (isAlive()) reloadStateAsync();
        });
    }

    private void selectTab(int tab) {
        activeTab = tab;
        updateTabs();
        searchBar.setVisibility(tab == TAB_WHITELIST ? View.GONE : View.VISIBLE);
        whitelistBar.setVisibility(tab == TAB_WHITELIST ? View.VISIBLE : View.GONE);
        searchEt.setHint(I18n.t(tab == TAB_INSTALLED ? S.store_search_installed_hint : S.store_search_hint));
        syncBrowseChrome();
        refreshBatchUpdateBar();
        applyFilterNow();
    }

    private void updateTabs() {
        String[] labels = {
            I18n.t(S.store_tab_browse),
            I18n.t(S.store_tab_installed_n, installedAll.size()),
            I18n.t(S.store_tab_whitelist_n, whitelist.size())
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
        if (activeTab == TAB_INSTALLED || (activeTab == TAB_BROWSE && isCuratedSource() && indexedCount < 0)) {
            applyFilterNow();
            return;
        }
        pendingSearch = this::runBrowseSearch;
        main.postDelayed(pendingSearch, 150);
    }

    private void applyFilterNow() {
        syncBrowseChrome();
        refreshBatchUpdateBar();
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
            int n = out.size();
            setStatusHintText(n == 0 ? "" : I18n.p(S.store_installed_count_one, S.store_installed_count_other, n, n));
            renderEmptyAndList();
        } else {
            whitelistList = new ArrayList<>(whitelist);
            int n = whitelistList.size();
            setStatusHintText(n == 0 ? "" : I18n.p(S.store_whitelist_count_one, S.store_whitelist_count_other, n, n));
            renderEmptyAndList();
        }
    }

    private void runBrowseSearch() {
        int gen = searchGen.incrementAndGet();
        syncBrowseChrome();
        if (isCuratedSource()) {
            String sys = NixStoreRepo.currentSystem();
            if (searchQuery.isEmpty()) {
                curatedBrowseMode = true;
                browseRows = Collections.emptyList();
                featuredRows = StoreFeaturedLogic.filter(featuredCatalog, sys, selectedCategoryId, "");
                browseActions = Collections.emptyList();
                int fn = featuredRows.size();
                setStatusHintText(fn == 0 ? "" : I18n.p(S.store_curated_count_one, S.store_curated_count_other, fn, fn));
                renderEmptyAndList();
                return;
            }
            if (indexedCount < 0) {
                curatedBrowseMode = true;
                browseRows = Collections.emptyList();
                featuredRows = StoreFeaturedLogic.filter(
                    featuredCatalog, sys, StoreFeaturedLogic.CATEGORY_ALL, searchQuery);
                browseActions = buildUnfetchedSearchActions(searchQuery);
                int fn = featuredRows.size();
                setStatusHintText(fn == 0 ? "" : I18n.p(S.store_curated_count_one, S.store_curated_count_other, fn, fn));
                renderEmptyAndList();
                return;
            }
        }

        curatedBrowseMode = false;
        featuredRows = Collections.emptyList();
        browseActions = Collections.emptyList();
        if (indexedCount < 0 || searchQuery.isEmpty()) {
            browseRows = Collections.emptyList();
            setStatusHintText("");
            renderEmptyAndList();
            return;
        }
        String q = searchQuery;
        NixStoreLogic.SourceState st = sourceState;
        Context app = getApplicationContext();
        setStatusHintText(I18n.t(S.store_searching));
        AsyncActionRunner.runAsync(this,
            () -> NixStoreRepo.search(app, st, q, SEARCH_LIMIT),
            res -> {
                if (gen != searchGen.get() || activeTab != TAB_BROWSE) return;
                curatedBrowseMode = false;
                browseRows = res.rows;
                setStatusHintText(res.totalMatches == 0 ? ""
                    : (res.totalMatches > res.rows.size()
                        ? I18n.t(S.store_matches_capped, res.totalMatches, res.rows.size())
                        : I18n.p(S.store_matches_one, S.store_matches_other, res.totalMatches, res.totalMatches)));
                renderEmptyAndList();
            },
            t -> {
                if (gen == searchGen.get()) setStatusHintText(I18n.t(S.store_search_failed, t.getMessage()));
            });
    }

    private List<StoreListAdapter.ActionItem> buildUnfetchedSearchActions(String query) {
        List<StoreListAdapter.ActionItem> out = new ArrayList<>(2);
        String trimmed = query != null ? query.trim() : "";
        if (NixStoreLogic.isValidAttr(trimmed)) {
            String srcLabel = sourceSpec != null ? sourceSpec.name : NixStoreLogic.DEFAULT_SOURCE_ID;
            out.add(new StoreListAdapter.ActionItem(
                R.drawable.ic_search,
                I18n.t(S.store_direct_probe_title, trimmed),
                I18n.t(S.store_direct_probe_sub, srcLabel),
                true,
                () -> openDirectAttrProbe(trimmed)));
        }
        out.add(new StoreListAdapter.ActionItem(
            R.drawable.ic_download,
            I18n.t(S.store_dl_full_index_title),
            I18n.t(S.store_dl_full_index_sub),
            false,
            this::startRefreshSource));
        return out;
    }

    private void openDirectAttrProbe(String attr) {
        if (!isAlive() || !NixStoreLogic.isValidAttr(attr)) return;
        NixStoreLogic.SourceSpec spec = sourceSpec != null ? sourceSpec : NixStoreLogic.SourceSpec.nixosUnstable();
        NixStoreLogic.SourceState st = sourceState != null ? sourceState : NixStoreLogic.SourceState.defaultFor(spec.id);
        NixStoreLogic.PkgRow row = new NixStoreLogic.PkgRow(attr, attr, "", false, "");
        StorePackageDialog.showPackageDialog(dialogHost, spec, st, row, findInstalledFor(spec.id, attr), "", false);
    }

    private void openFeaturedItem(StoreFeaturedLogic.FeaturedItem item) {
        if (!isAlive() || item == null) return;
        NixStoreLogic.PkgRow row = item.toPkgRow(I18n.isChinese());
        NixStoreLogic.InstalledPkg existing = findInstalledFor(item.sourceId, item.attr);
        if (item.sourceId.equals(sourceId) && sourceSpec != null && sourceState != null) {
            StorePackageDialog.showPackageDialog(dialogHost, sourceSpec, sourceState, row, existing, "", false);
            return;
        }
        Context app = getApplicationContext();
        String targetSid = item.sourceId;
        AsyncActionRunner.runBackground(() -> {
            NixStoreLogic.SourceSpec targetSpec = NixStoreRepo.findSource(app, targetSid);
            NixStoreLogic.SourceState targetState = NixStoreRepo.loadSource(app, targetSpec.id);
            main.post(() -> {
                if (!isAlive()) return;
                StorePackageDialog.showPackageDialog(dialogHost, targetSpec, targetState, row, existing, "", false);
            });
        });
    }

    private void renderEmptyAndList() {
        adapter.updateData(activeTab, curatedBrowseMode, browseRows, featuredRows, browseActions,
            installedFiltered, whitelistList, installedByAttr, installedBySourceAttr,
            installedUpdates, whitelist, sourceNames);
        emptyBox.removeAllViews();
        int count = adapter.getCount();
        if (count > 0) {
            emptyBox.setVisibility(View.GONE);
            listView.setVisibility(View.VISIBLE);
            return;
        }
        listView.setVisibility(View.GONE);
        if (!stateLoaded && activeTab == TAB_BROWSE) {
            emptyBox.setVisibility(View.GONE);
            return;
        }
        emptyBox.setVisibility(View.VISIBLE);
        if (activeTab == TAB_BROWSE) {
            if (indexedCount < 0) {
                String label = sourceSpec != null ? sourceSpec.name : sourceId;
                TextView tv = UiKit.text(this,
                    I18n.t(S.store_empty_unfetched, label, sourceState.shortRev()),
                    14f, p.textSecondary, UiKit.SANS);
                tv.setGravity(Gravity.CENTER);
                emptyBox.addView(tv);
                LinearLayout btn = UiKit.tonalButton(this, I18n.t(S.store_fetch_index), R.drawable.ic_download,
                    p.accentSoft, p.accentText, p.accentPressed);
                btn.setOnClickListener(v -> startRefreshSource());
                emptyBox.addView(btn, UiKit.lpWrap(this, 0, 14, 0, 0));
            } else if (searchQuery.isEmpty()) {
                boolean flakeScan = sourceSpec != null && sourceSpec.isFlake() && sourceSpec.indexUrl.isEmpty();
                TextView tv = UiKit.text(this,
                    I18n.t(flakeScan ? S.store_empty_search_flake : S.store_empty_search_channel, indexedCount),
                    13.5f, p.textSecondary, UiKit.SANS);
                tv.setGravity(Gravity.CENTER);
                emptyBox.addView(tv);
            } else {
                TextView tv = UiKit.text(this, I18n.t(S.store_empty_no_match, searchQuery),
                    14f, p.textSecondary, UiKit.SANS);
                tv.setGravity(Gravity.CENTER);
                emptyBox.addView(tv);
            }
        } else if (activeTab == TAB_INSTALLED) {
            String msg = I18n.t(searchQuery.isEmpty() ? S.store_empty_installed : S.store_empty_installed_filter);
            emptyBox.addView(UiKit.text(this, msg, 14f, p.textSecondary, UiKit.SANS));
        } else {
            emptyBox.addView(UiKit.text(this, I18n.t(S.store_empty_whitelist), 14f, p.textSecondary, UiKit.SANS));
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
        pm.getMenu().add(0, manageId, all.size(), I18n.t(S.store_menu_manage_sources_dots));
        pm.setOnMenuItemClickListener(item -> {
            int id = item.getItemId();
            if (id == manageId) {
                startActivity(new Intent(this, SourcesActivity.class));
            } else if (id >= 1 && id <= all.size()) {
                sourceSpec = all.get(id - 1);
                sourceId = sourceSpec.id;
                StorePrefs.setLastStoreSource(this, sourceId);
                reloadStateAsync();
            }
            return true;
        });
        pm.show();
    }

    private void showMoreMenu(View anchor) {
        PopupMenu pm = new PopupMenu(this, anchor);
        pm.getMenu().add(0, 1, 0, I18n.t(S.store_menu_update_source));
        pm.getMenu().add(0, 5, 1, I18n.t(S.store_menu_source_history));
        pm.getMenu().add(0, 4, 2, I18n.t(S.store_menu_manage_sources));
        pm.getMenu().add(0, 3, 3, I18n.t(S.store_menu_mirrors_caches));
        pm.getMenu().add(0, 2, 4, I18n.t(S.store_menu_gc));
        pm.setOnMenuItemClickListener(item -> {
            int id = item.getItemId();
            if (id == 1) startRefreshSource();
            else if (id == 5) StorePackageDialog.showSourceHistoryDialog(dialogHost);
            else if (id == 2) confirmGc();
            else if (id == 3) startActivity(new Intent(this, MirrorsActivity.class));
            else if (id == 4) startActivity(new Intent(this, SourcesActivity.class));
            return true;
        });
        pm.show();
    }

    private void startRefreshSource() {
        runCancellableOp(I18n.t(S.store_op_refresh), true, (cancel, onStatus) ->
            NixStoreRepo.refreshSource(getApplicationContext(), instance, sourceId, cancel, onStatus),
            res -> {
                sourceState = res.source;
                indexedCount = res.packageCount;
                updateHeaderMeta();
                String msg;
                if (!res.revChanged) {
                    msg = I18n.t(S.store_refresh_latest, res.source.shortRev(), res.packageCount);
                } else if (res.previousRev.isEmpty()) {
                    msg = I18n.t(S.store_refresh_fetched, res.source.shortRev(), res.packageCount);
                } else {
                    msg = I18n.t(S.store_refresh_updated, NixStoreLogic.shortRev(res.previousRev),
                        res.source.shortRev(), res.packageCount);
                }
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
                reloadStateAsync();
            });
    }

    private void refreshReclaimBar() {
        NixGcHelper.updateUninstallReclaimBar(this, p, reclaimBar,
            uninstalledThisSession, reclaimBarDismissed,
            () -> reclaimBarDismissed = true,
            () -> {
                uninstalledThisSession = 0;
                reclaimBarDismissed = false;
                refreshReclaimBar();
                reloadStateAsync();
            });
    }

    private void confirmGc() {
        NixGcHelper.confirmAndRunGc(this, p, () -> {
            uninstalledThisSession = 0;
            reclaimBarDismissed = false;
            refreshReclaimBar();
            reloadStateAsync();
        });
    }

    private void setWhitelisted(String attr, boolean allow) {
        if (allow) whitelist.add(attr);
        else whitelist.remove(attr);
        StorePrefs.setBuildWhitelist(this, whitelist);
        whitelistList = new ArrayList<>(whitelist);
        updateTabs();
        if (activeTab == TAB_WHITELIST) applyFilterNow();
        else adapter.updateData(activeTab, curatedBrowseMode, browseRows, featuredRows, browseActions,
            installedFiltered, whitelistList, installedByAttr, installedBySourceAttr,
            installedUpdates, whitelist, sourceNames);
    }

    private void confirmRemove(NixStoreLogic.InstalledPkg pkg) {
        UiKit.styledConfirmDialog(this, p, I18n.t(S.store_uninstall_title, pkg.displayTitle()),
            I18n.t(S.store_uninstall_msg, instance.name), I18n.t(S.common_uninstall), true,
            () -> runCancellableOp(I18n.t(S.store_op_uninstall, pkg.displayTitle()), true, (cancel, onStatus) -> {
                NixStoreRepo.removePackage(getApplicationContext(), instance, pkg, cancel, onStatus);
                return null;
            }, unused -> {
                Toast.makeText(this, I18n.t(S.store_uninstalled, pkg.displayTitle()), Toast.LENGTH_SHORT).show();
                uninstalledThisSession++;
                reclaimBarDismissed = false;
                refreshReclaimBar();
                reloadStateAsync();
            }));
    }

    <T> void runCancellableOp(String title, boolean cancellable, OpBody<T> body, Consumer<T> onDone) {
        runCancellableOp(title, cancellable, body, onDone, null);
    }

    <T> void runCancellableOp(String title, boolean cancellable, OpBody<T> body,
                              Consumer<T> onDone, Consumer<Throwable> onError) {
        if (!isAlive() || activeOp.get() != null || batchUpdateActive) return;
        HttpClient.CancelToken tok = AsyncActionRunner.runWithProgress(this, p, title,
            I18n.t(S.common_preparing), cancellable, I18n.t(S.turnip_op_failed),
            (cancel, progress) -> body.run(cancel, msg -> progress.onStage(msg, 0)),
            res -> {
                activeOp.set(null);
                if (onDone != null) onDone.accept(res);
            },
            () -> {
                activeOp.set(null);
                Toast.makeText(this, I18n.t(S.tapply_cancelled_reason), Toast.LENGTH_SHORT).show();
            },
            t -> {
                activeOp.set(null);
                if (onError != null) {
                    onError.accept(t);
                } else {
                    AsyncActionRunner.showError(this, p, I18n.t(S.turnip_op_failed), t);
                }
            });
        activeOp.set(tok);
    }

    private int sidePad() {
        int swPx = getResources().getDisplayMetrics().widthPixels;
        int maxPx = UiKit.maxContentWidthPx(this, true);
        return dp(16) + Math.max(0, (swPx - maxPx) / 2);
    }
}
