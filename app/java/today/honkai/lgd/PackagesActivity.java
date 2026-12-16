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
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONArray;
import org.json.JSONObject;

/** Minimal package browser backed by the guest distro's own package manager (pacman first). */
public final class PackagesActivity extends Activity {
    static final String EXTRA_INSTANCE_ID = "instance_id";

    private static final int TAB_SEARCH = 0;
    private static final int TAB_AUR = 1;
    private static final int TAB_INSTALLED = 2;
    private static final int MAX_RENDER = 200;
    private static final int MAX_QUERY_BYTES = 2 * 1024 * 1024;
    private static final long QUERY_TIMEOUT_MS = 20_000L;

    private final Handler main = new Handler(Looper.getMainLooper());
    private UiKit.Palette p;
    private String instanceId;
    private PackageLogic.Backend backend;
    private int lastCols = 1;
    private int activeTab = TAB_SEARCH;
    private boolean updatingSearch;
    private boolean hasSearched;
    private boolean hasSearchedAur;
    private boolean installedLoaded;
    private boolean pendingRefresh;
    private String searchDraft = "";
    private String lastSearchQuery = "";
    private String aurDraft = "";
    private String lastAurQuery = "";
    private String installedFilter = "";
    private List<PackageLogic.PkgEntry> searchResults = Collections.emptyList();
    private List<PackageLogic.PkgEntry> aurResults = Collections.emptyList();
    private List<PackageLogic.PkgEntry> installedResults = Collections.emptyList();
    private final Map<String, String> installedMap = new HashMap<>();
    private String searchDiag = "";
    private String aurDiag = "";
    private boolean searchTruncated;

    private final TextView[] tabViews = new TextView[3];
    private LinearLayout syncBanner;
    private EditText searchEt;
    private ImageView clearBtn;
    private TextView goBtn;
    private TextView hintView;
    private ProgressBar progress;
    private LinearLayout listContainer;

    private PipeTask listTask;
    private PipeTask infoTask;

    private static final class PipeTask {
        final AtomicInteger pid = new AtomicInteger(-1);
        final AtomicReference<HttpURLConnection> conn = new AtomicReference<>();
        final AtomicBoolean cancelled = new AtomicBoolean(false);
        Runnable timeoutCb;

        void cancel(Handler h) {
            cancelled.set(true);
            if (h != null && timeoutCb != null) h.removeCallbacks(timeoutCb);
            int p = pid.getAndSet(-1);
            HttpURLConnection c = conn.getAndSet(null);
            if (p > 0 || c != null) {
                Thread t = new Thread(() -> {
                    if (p > 0) PtyBridge.killGroup(p, false);
                    if (c != null) try { c.disconnect(); } catch (Throwable ignored) {}
                }, "KillPkg");
                t.setDaemon(true);
                t.start();
            }
        }
    }

    private interface QueryCallback {
        void onDone(int rc, String body, boolean truncated, boolean timedOut);
    }

    static PackageLogic.Backend detectBackend(File rootfs) {
        if (rootfs == null || !rootfs.isDirectory()) return null;
        return PackageLogic.detectBackend(vp -> {
            File f = AppCatalog.resolveGuestPath(rootfs, vp);
            return f != null && f.isFile();
        });
    }

    static String syncKeyFor(Instance inst) {
        if (inst == null) return "";
        File rootfs = inst.rootfsDir();
        if ("archarm".equals(inst.distroId) || detectBackend(rootfs) != null) return "archarm";
        File pm = rootfs.isDirectory() ? AppCatalog.resolveGuestPath(rootfs, "/etc/pacman.conf") : null;
        if (pm != null && pm.isFile()) return "archarm";
        if ("ubuntu".equals(inst.distroId) || "alpine".equals(inst.distroId)) return inst.distroId;
        return "";
    }

    static boolean isArchlinuxcnActive(Instance inst) {
        if (inst == null) return false;
        if (inst.archlinuxcn) return true;
        File conf = AppCatalog.resolveGuestPath(inst.rootfsDir(), "/etc/pacman.conf");
        if (conf == null || !conf.isFile() || conf.length() > 256 * 1024) return false;
        try {
            return MirrorLogic.hasPacmanSection(
                new String(Files.readAllBytes(conf.toPath()), StandardCharsets.UTF_8), "archlinuxcn");
        } catch (Throwable ignored) {
            return false;
        }
    }

    static void launchSyncSources(Activity act, Instance inst, String syncKey, Runnable beforeStart) {
        if (inst == null) return;
        boolean archCn = ("archarm".equals(syncKey) || "pacman".equals(syncKey)) && isArchlinuxcnActive(inst);
        String cmd = PackageLogic.syncSourcesCmd(syncKey, archCn);
        if (cmd.isEmpty()) {
            Toast.makeText(act, "当前发行版无需手动同步源", Toast.LENGTH_SHORT).show();
            return;
        }
        String label = archCn ? "同步源并检查 archlinuxcn-keyring" : cmd;
        Runnable go = () -> {
            if (beforeStart != null) beforeStart.run();
            AppCatalog.invalidate(inst.id);
            Intent i = new Intent(act, TerminalActivity.class);
            i.putExtra(TerminalActivity.EXTRA_INSTANCE_ID, inst.id);
            i.putExtra(TerminalActivity.EXTRA_TITLE, "同步软件源");
            i.putExtra(TerminalActivity.EXTRA_CMD, PackageLogic.wrapInteractiveCmd(label, cmd));
            i.putExtra(TerminalActivity.EXTRA_INVALIDATE_APPS, true);
            act.startActivity(i);
        };
        if (!inst.fakeRoot) {
            new AlertDialog.Builder(act)
                .setTitle("未开启 fake-root")
                .setMessage("当前实例未开启 fake-root，更新软件源可能因权限不足失败。仍要继续吗？")
                .setPositiveButton("继续", (d, w) -> go.run())
                .setNegativeButton("取消", null)
                .show();
            return;
        }
        go.run();
    }

    private static boolean hasSyncDb(File rootfs, PackageLogic.Backend b) {
        String dir = b.syncDbDir();
        if (dir == null || dir.isEmpty()) return true;
        File f = AppCatalog.resolveGuestPath(rootfs, dir);
        File[] files = (f != null && f.isDirectory()) ? f.listFiles() : null;
        if (files == null) return false;
        for (File item : files) {
            if (item.isFile() && item.getName().endsWith(".db")) return true;
        }
        return false;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        p = UiKit.applyThemeAndBars(this);
        lastCols = UiKit.gridColumns(this);
        instanceId = getIntent() != null ? getIntent().getStringExtra(EXTRA_INSTANCE_ID) : "";
        Instance inst = InstanceStore.find(this, instanceId);
        if (inst == null) {
            Toast.makeText(this, "实例不存在", Toast.LENGTH_SHORT).show();
            finish();
            return;
        }
        backend = detectBackend(inst.rootfsDir());
        if (backend == null) {
            Toast.makeText(this, "当前实例暂不支持软件包管理（目前仅支持 Pacman / Arch）", Toast.LENGTH_LONG).show();
            finish();
            return;
        }

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(p.bg);

        LinearLayout topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        ImageView back = UiKit.iconButton(this, p, R.drawable.ic_back, p.textPrimary, "返回");
        back.setOnClickListener(v -> finish());
        topBar.addView(back);
        topBar.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1f));
        ImageView cfgBtn = UiKit.iconButton(this, p, R.drawable.ic_tune, p.textPrimary, "编辑软件源配置");
        cfgBtn.setOnClickListener(v -> {
            pendingRefresh = true;
            ConfigEditorActivity.open(this, inst.id, null);
        });
        topBar.addView(cfgBtn);
        ImageView syncBtn = UiKit.iconButton(this, p, R.drawable.ic_refresh, p.textPrimary, "同步并更新软件源");
        syncBtn.setOnClickListener(v -> confirmSync(inst));
        topBar.addView(syncBtn, UiKit.lpWrap(this, 2, 0, 0, 0));
        root.addView(topBar, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        LinearLayout col = UiKit.centeredColumn(this, true);

        TextView title = UiKit.text(this, "软件包", 28f, p.textPrimary, UiKit.SANS_BOLD);
        title.setPadding(dp(2), dp(8), 0, dp(2));
        col.addView(title);

        TextView sub = UiKit.text(this, inst.name + "  ·  " + backend.label(), 14f, p.textSecondary, UiKit.SANS);
        sub.setPadding(dp(2), 0, 0, dp(14));
        col.addView(sub);

        syncBanner = buildSyncBanner(inst);
        LinearLayout.LayoutParams sblp0 = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sblp0.bottomMargin = dp(12);
        col.addView(syncBanner, sblp0);
        updateSyncBanner(inst);

        LinearLayout tabs = new LinearLayout(this);
        tabs.setOrientation(LinearLayout.HORIZONTAL);
        String[] labels = { "搜索源", "AUR", "已安装" };
        for (int i = 0; i < 3; i++) {
            int idx = i;
            TextView tv = UiKit.text(this, labels[i], 14f, p.textSecondary, UiKit.SANS_MED);
            tv.setGravity(Gravity.CENTER);
            tv.setMinimumHeight(dp(42));
            tv.setClickable(true);
            tv.setFocusable(true);
            tv.setOnClickListener(v -> selectTab(idx));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            if (i > 0) lp.setMarginStart(dp(8));
            tabs.addView(tv, lp);
            tabViews[i] = tv;
        }
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tlp.bottomMargin = dp(12);
        col.addView(tabs, tlp);

        LinearLayout searchBar = new LinearLayout(this);
        searchBar.setOrientation(LinearLayout.HORIZONTAL);
        searchBar.setGravity(Gravity.CENTER_VERTICAL);
        searchBar.setBackground(UiKit.roundRect(this, p.surfaceMuted, 16f));
        searchBar.setMinimumHeight(dp(46));
        searchBar.setPadding(dp(14), dp(4), dp(6), dp(4));

        ImageView sIcon = new ImageView(this);
        sIcon.setImageResource(R.drawable.ic_search);
        sIcon.setImageTintList(ColorStateList.valueOf(p.textTertiary));
        searchBar.addView(sIcon, new LinearLayout.LayoutParams(dp(18), dp(18)));

        searchEt = new EditText(this);
        searchEt.setBackground(null);
        searchEt.setSingleLine(true);
        searchEt.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        searchEt.setHintTextColor(p.textTertiary);
        searchEt.setTextColor(p.textPrimary);
        searchEt.setTextSize(14.5f);
        searchEt.setTypeface(UiKit.SANS);
        searchEt.setPadding(dp(10), dp(6), dp(4), dp(6));
        searchEt.setOnEditorActionListener((v, actionId, ev) -> {
            boolean hwEnter = actionId == EditorInfo.IME_NULL && ev != null
                && ev.getKeyCode() == KeyEvent.KEYCODE_ENTER && ev.getAction() == KeyEvent.ACTION_DOWN;
            if (actionId == EditorInfo.IME_ACTION_SEARCH || hwEnter) {
                if (activeTab == TAB_SEARCH || activeTab == TAB_AUR) runSearch();
                hideKeyboard();
                return true;
            }
            return false;
        });
        searchEt.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void afterTextChanged(Editable s) {
                if (updatingSearch) return;
                String txt = s != null ? s.toString() : "";
                clearBtn.setVisibility(txt.isEmpty() ? View.GONE : View.VISIBLE);
                if (activeTab == TAB_SEARCH) {
                    searchDraft = txt;
                } else if (activeTab == TAB_AUR) {
                    aurDraft = txt;
                } else {
                    installedFilter = txt.trim().toLowerCase(Locale.ROOT);
                    renderList();
                }
            }
        });
        searchBar.addView(searchEt, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        clearBtn = UiKit.iconButton(this, p, R.drawable.ic_close, p.textTertiary, "清空");
        clearBtn.setLayoutParams(new LinearLayout.LayoutParams(dp(34), dp(34)));
        clearBtn.setPadding(dp(8), dp(8), dp(8), dp(8));
        clearBtn.setVisibility(View.GONE);
        clearBtn.setOnClickListener(v -> searchEt.setText(""));
        searchBar.addView(clearBtn);

        goBtn = UiKit.text(this, "搜索", 13f, p.accentText, UiKit.SANS_MED);
        goBtn.setGravity(Gravity.CENTER);
        goBtn.setBackground(UiKit.rippleRound(this, p.accentSoft, p.accentPressed, 12f));
        goBtn.setPadding(dp(12), dp(7), dp(12), dp(7));
        goBtn.setClickable(true);
        goBtn.setFocusable(true);
        goBtn.setOnClickListener(v -> { runSearch(); hideKeyboard(); });
        searchBar.addView(goBtn, UiKit.lpWrap(this, 4, 0, 0, 0));

        LinearLayout.LayoutParams sblp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sblp.bottomMargin = dp(10);
        col.addView(searchBar, sblp);

        LinearLayout statusRow = new LinearLayout(this);
        statusRow.setOrientation(LinearLayout.HORIZONTAL);
        statusRow.setGravity(Gravity.CENTER_VERTICAL);
        statusRow.setPadding(dp(2), dp(2), dp(2), dp(8));
        hintView = UiKit.text(this, "", 12.5f, p.textSecondary, UiKit.SANS);
        statusRow.addView(hintView, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        progress = new ProgressBar(this, null, android.R.attr.progressBarStyleSmall);
        progress.setVisibility(View.GONE);
        statusRow.addView(progress);
        col.addView(statusRow, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        listContainer = new LinearLayout(this);
        listContainer.setOrientation(LinearLayout.VERTICAL);
        col.addView(listContainer, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        scroll.addView(col);
        root.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        setContentView(root);

        UiKit.applySystemBarInsets(root, (l, t, r, b) -> {
            topBar.setPadding(dp(10) + l, t + dp(6), dp(10) + r, dp(4));
            scroll.setPadding(l, 0, r, b + dp(12));
        });

        selectTab(TAB_SEARCH);
    }

    private LinearLayout buildSyncBanner(Instance inst) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.HORIZONTAL);
        card.setGravity(Gravity.CENTER_VERTICAL);
        card.setBackground(UiKit.roundRect(this, p.accentSoft, 14f));
        card.setPadding(dp(14), dp(10), dp(12), dp(10));
        TextView tv = UiKit.text(this, "尚未发现本地软件源索引，请先同步更新后再搜索。", 12.5f, p.accentText, UiKit.SANS);
        card.addView(tv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView btn = UiKit.text(this, "同步", 13f, p.accentText, UiKit.SANS_BOLD);
        btn.setPadding(dp(10), dp(6), dp(6), dp(6));
        btn.setClickable(true);
        btn.setFocusable(true);
        btn.setOnClickListener(v -> confirmSync(inst));
        card.addView(btn);
        return card;
    }

    private void updateSyncBanner(Instance inst) {
        if (syncBanner != null && inst != null && backend != null) {
            syncBanner.setVisibility(hasSyncDb(inst.rootfsDir(), backend) ? View.GONE : View.VISIBLE);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (UiKit.isDark(this) != p.dark) { recreate(); return; }
        WaylandServer.setForeground(this, true);
        Instance inst = InstanceStore.find(this, instanceId);
        if (inst == null) { finish(); return; }
        updateSyncBanner(inst);
        if (pendingRefresh) {
            pendingRefresh = false;
            installedLoaded = false;
            installedMap.clear();
            AppCatalog.invalidate(inst.id);
            if (activeTab == TAB_INSTALLED) loadInstalled();
            else if (activeTab == TAB_AUR && !lastAurQuery.isEmpty()) executeAurSearch(lastAurQuery);
            else if (activeTab == TAB_SEARCH && !lastSearchQuery.isEmpty()) executeSearch(lastSearchQuery);
        }
    }

    @Override
    protected void onPause() {
        WaylandServer.setForeground(this, false);
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        if (listTask != null) { listTask.cancel(main); listTask = null; }
        if (infoTask != null) { infoTask.cancel(main); infoTask = null; }
        super.onDestroy();
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (UiKit.isDark(this) != p.dark || UiKit.gridColumns(this) != lastCols) recreate();
    }

    private void selectTab(int idx) {
        activeTab = idx;
        if (listTask != null) {
            listTask.cancel(main);
            listTask = null;
            setLoading(false, "");
        }
        for (int i = 0; i < 3; i++) {
            boolean sel = i == idx;
            tabViews[i].setTextColor(sel ? p.textPrimary : p.textSecondary);
            tabViews[i].setTypeface(sel ? UiKit.SANS_BOLD : UiKit.SANS_MED);
            tabViews[i].setBackground(sel
                ? UiKit.roundRect(this, p.surface, 14f)
                : UiKit.roundRectStroke(this, p.bg, p.stroke, 1f, 14f));
        }
        updatingSearch = true;
        String text = idx == TAB_SEARCH ? searchDraft : (idx == TAB_AUR ? aurDraft : installedFilter);
        searchEt.setText(text);
        searchEt.setSelection(text.length());
        searchEt.setHint(idx == TAB_SEARCH ? "输入关键词搜索软件源（如 firefox）"
            : (idx == TAB_AUR ? "输入关键词搜索 AUR（需联网）" : "筛选已显式安装的软件包"));
        clearBtn.setVisibility(text.isEmpty() ? View.GONE : View.VISIBLE);
        goBtn.setVisibility(idx == TAB_INSTALLED ? View.GONE : View.VISIBLE);
        updatingSearch = false;

        if (idx == TAB_INSTALLED && !installedLoaded) {
            loadInstalled();
        } else {
            renderList();
        }
    }

    private void runSearch() {
        String q = PackageLogic.sanitizeSearchQuery(searchEt.getText() != null ? searchEt.getText().toString() : "");
        if (q.isEmpty()) {
            Toast.makeText(this, "请输入搜索关键词", Toast.LENGTH_SHORT).show();
            return;
        }
        if (activeTab == TAB_AUR) executeAurSearch(q);
        else executeSearch(q);
    }

    private void executeAurSearch(String q) {
        Instance inst = InstanceStore.find(this, instanceId);
        if (inst == null) return;
        String url = PackageLogic.aurSearchUrl(Distro.getAurUrl(this), q);
        if (url.isEmpty()) return;
        lastAurQuery = q;
        aurDiag = "";
        setLoading(true, "正在搜索 AUR \"" + q + "\"…");
        if (listTask != null) listTask.cancel(main);
        listTask = runHttpQuery(inst, url, (rc, body, truncated, timedOut) -> {
            listTask = null;
            if (isDestroyed() || activeTab != TAB_AUR) return;
            hasSearchedAur = true;
            setLoading(false, "");
            if (timedOut) {
                aurResults = Collections.emptyList();
                aurDiag = "AUR 查询超时（20 秒），请检查网络或代理设置。";
            } else if (rc != 0) {
                aurResults = Collections.emptyList();
                aurDiag = body;
            } else {
                String[] errOut = new String[1];
                aurResults = parseAurSearch(body, errOut);
                aurDiag = errOut[0] != null ? errOut[0] : "";
            }
            renderList();
        });
    }

    private void executeSearch(String q) {
        Instance inst = InstanceStore.find(this, instanceId);
        if (inst == null) return;
        String cmd = backend.searchCmd(q);
        if (cmd.isEmpty()) return;
        lastSearchQuery = q;
        searchDiag = "";
        searchTruncated = false;
        setLoading(true, "正在搜索 \"" + q + "\"…");
        if (listTask != null) listTask.cancel(main);
        listTask = runPipeQuery(inst, cmd, (rc, body, truncated, timedOut) -> {
            listTask = null;
            if (isDestroyed() || activeTab != TAB_SEARCH) return;
            hasSearched = true;
            setLoading(false, "");
            if (timedOut) {
                searchResults = Collections.emptyList();
                searchDiag = "查询超时（20 秒），请稍后重试或缩小关键词。";
            } else {
                searchResults = backend.parseSearch(body);
                searchTruncated = truncated;
                String diag = PackageLogic.extractDiagnostics(body);
                if (!diag.isEmpty()) searchDiag = diag;
                else if (rc != 0 && rc != 1 && searchResults.isEmpty()) searchDiag = "查询失败（退出码 " + rc + "）";
            }
            renderList();
        });
    }

    private void loadInstalled() {
        Instance inst = InstanceStore.find(this, instanceId);
        if (inst == null) return;
        setLoading(true, "正在读取已安装列表…");
        if (listTask != null) listTask.cancel(main);
        listTask = runPipeQuery(inst, backend.listInstalledCmd(), (rc, body, truncated, timedOut) -> {
            listTask = null;
            if (isDestroyed() || activeTab != TAB_INSTALLED) return;
            setLoading(false, "");
            if (timedOut) {
                hintView.setText("读取已安装列表超时");
                return;
            }
            installedResults = backend.parseInstalled(body);
            installedMap.clear();
            for (PackageLogic.PkgEntry e : installedResults) installedMap.put(e.name, e.version);
            installedLoaded = (rc == 0);
            if (rc != 0 && installedResults.isEmpty()) {
                String diag = PackageLogic.extractDiagnostics(body);
                hintView.setText(diag.isEmpty() ? "读取失败（退出码 " + rc + "）" : diag);
            }
            renderList();
        });
    }

    private void setLoading(boolean loading, String msg) {
        progress.setVisibility(loading ? View.VISIBLE : View.GONE);
        if (!msg.isEmpty()) hintView.setText(msg);
    }

    private void renderList() {
        listContainer.removeAllViews();
        if (progress.getVisibility() == View.VISIBLE) return;
        List<PackageLogic.PkgEntry> src;
        if (activeTab == TAB_SEARCH) {
            if (!hasSearched) {
                hintView.setText("按实例已配置的 pacman 源搜索；支持多关键词空格分隔");
                return;
            }
            src = searchResults;
            StringBuilder h = new StringBuilder();
            if (src.isEmpty()) {
                h.append(!searchDiag.isEmpty() ? searchDiag : "未找到匹配的软件包");
            } else {
                h.append("找到 ").append(src.size()).append(" 个结果");
                if (src.size() > MAX_RENDER) h.append("（仅显示前 ").append(MAX_RENDER).append(" 条）");
                if (searchTruncated) h.append(" · 输出已截断");
                if (!searchDiag.isEmpty()) h.append(" · ").append(searchDiag.replace('\n', ' '));
            }
            hintView.setText(h.toString());
        } else if (activeTab == TAB_AUR) {
            if (!hasSearchedAur) {
                String aurHost = Distro.getAurUrl(this);
                hintView.setText("搜索 " + aurHost + "（按投票排序，安装将在终端通过 makepkg 构建）");
                return;
            }
            src = aurResults;
            if (src.isEmpty()) {
                hintView.setText(!aurDiag.isEmpty() ? aurDiag : "未找到匹配的 AUR 软件包");
            } else {
                String h = "找到 " + src.size() + " 个 AUR 结果";
                if (src.size() > MAX_RENDER) h += "（仅显示前 " + MAX_RENDER + " 条）";
                if (!installedLoaded) h += " · 切换到「已安装」后可同步已装状态";
                hintView.setText(h);
            }
        } else {
            if (installedFilter.isEmpty()) {
                src = installedResults;
            } else {
                src = new ArrayList<>();
                for (PackageLogic.PkgEntry e : installedResults) {
                    if (e.name.toLowerCase(Locale.ROOT).contains(installedFilter)) src.add(e);
                }
            }
            if (src.isEmpty()) {
                if (installedLoaded) hintView.setText(installedFilter.isEmpty() ? "暂无显式安装的软件包" : "没有匹配的已安装软件包");
            } else {
                String h = "共 " + src.size() + " 个显式安装包";
                if (src.size() > MAX_RENDER) h += "（仅显示前 " + MAX_RENDER + " 条）";
                hintView.setText(h);
            }
        }

        int limit = Math.min(src.size(), MAX_RENDER);
        List<View> cards = new ArrayList<>(limit);
        for (int i = 0; i < limit; i++) cards.add(buildPkgCard(src.get(i)));
        UiKit.addToGrid(this, listContainer, cards, UiKit.gridColumns(this), 8);
    }

    private View buildPkgCard(PackageLogic.PkgEntry e) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.HORIZONTAL);
        card.setGravity(Gravity.CENTER_VERTICAL);
        card.setBackground(UiKit.rippleRound(this, p.surface, p.surfacePressed, 16f));
        card.setClickable(true);
        card.setFocusable(true);
        card.setPadding(dp(14), dp(11), dp(12), dp(11));
        card.setOnClickListener(v -> showPkgDetail(e));

        LinearLayout info = new LinearLayout(this);
        info.setOrientation(LinearLayout.VERTICAL);

        TextView nameTv = UiKit.text(this, e.name, 15f, p.textPrimary, UiKit.SANS_MED);
        UiKit.ellipsizeSingle(nameTv);
        info.addView(nameTv);

        StringBuilder meta = new StringBuilder();
        if (!e.repo.isEmpty()) meta.append(e.repo).append(" · ");
        meta.append(e.version);
        if (e.isAur) meta.append(" · ★ ").append(e.votes);
        if (e.isOutdated()) meta.append("（已装 ").append(e.installedVersion).append("）");
        if (e.outOfDate) meta.append(" · 已过期");
        if (!e.groups.isEmpty()) meta.append(" · ").append(e.groups);
        TextView metaTv = UiKit.text(this, meta.toString(), 11.5f, p.textTertiary, UiKit.SANS);
        UiKit.ellipsizeSingle(metaTv);
        metaTv.setPadding(0, dp(2), 0, 0);
        info.addView(metaTv);

        if (!e.description.isEmpty()) {
            TextView descTv = UiKit.text(this, e.description, 12.5f, p.textSecondary, UiKit.SANS);
            descTv.setMaxLines(2);
            descTv.setEllipsize(TextUtils.TruncateAt.END);
            descTv.setPadding(0, dp(3), 0, 0);
            info.addView(descTv);
        }

        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        ilp.setMarginEnd(dp(10));
        card.addView(info, ilp);

        String badge;
        int bg, fg;
        if (e.isOutdated()) {
            badge = "可更新"; bg = p.accentSoft; fg = p.accentText;
        } else if (e.installed) {
            badge = "已安装"; bg = p.greenPill; fg = p.greenPillText;
        } else if (e.isAur) {
            badge = "构建"; bg = p.surfaceMuted; fg = p.textSecondary;
        } else {
            badge = "安装"; bg = p.surfaceMuted; fg = p.textSecondary;
        }
        card.addView(UiKit.pill(this, badge, bg, fg, 0, 24, 11f, 999f));
        return card;
    }

    private void showPkgDetail(PackageLogic.PkgEntry e) {
        Instance inst = InstanceStore.find(this, instanceId);
        if (inst == null) return;
        if (!PackageLogic.isValidPkgName(e.name)) return;

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(10), dp(20), dp(4));

        TextView bodyTv = UiKit.text(this, "正在加载详情…", 12f, p.textPrimary, Typeface.MONOSPACE);
        bodyTv.setTextIsSelectable(true);
        bodyTv.setLineSpacing(dp(2), 1f);
        box.addView(bodyTv);

        ScrollView sv = new ScrollView(this);
        sv.addView(box);

        AlertDialog.Builder b = new AlertDialog.Builder(this)
            .setTitle(e.name)
            .setView(sv)
            .setNegativeButton("关闭", null);
        if (e.isAur) {
            String aurCmd = PackageLogic.aurInstallCmd(Distro.getAurUrl(this), e.name, e.pkgBase);
            String aurLbl = "[AUR] 构建并安装 " + e.name;
            if (!e.installed) {
                b.setPositiveButton("构建并安装", (d, w) -> launchPkgAction(inst, "AUR: " + e.name, aurLbl, aurCmd));
            } else if (e.isOutdated()) {
                b.setPositiveButton("重新构建更新", (d, w) -> launchPkgAction(inst, "AUR: " + e.name, aurLbl, aurCmd));
                b.setNeutralButton("卸载", (d, w) -> launchPkgAction(inst, "卸载 " + e.name, backend.removeCmd(e.name), backend.removeCmd(e.name)));
            } else {
                b.setPositiveButton("卸载", (d, w) -> launchPkgAction(inst, "卸载 " + e.name, backend.removeCmd(e.name), backend.removeCmd(e.name)));
            }
        } else if (!e.installed) {
            String cUp = backend.installCmd(e.name, true);
            String cIn = backend.installCmd(e.name, false);
            b.setPositiveButton("更新并安装", (d, w) -> launchPkgAction(inst, "安装 " + e.name, cUp, cUp));
            b.setNeutralButton("仅安装", (d, w) -> launchPkgAction(inst, "安装 " + e.name, cIn, cIn));
        } else if (e.isOutdated()) {
            String cUp = backend.installCmd(e.name, true);
            String cRm = backend.removeCmd(e.name);
            b.setPositiveButton("更新", (d, w) -> launchPkgAction(inst, "更新 " + e.name, cUp, cUp));
            b.setNeutralButton("卸载", (d, w) -> launchPkgAction(inst, "卸载 " + e.name, cRm, cRm));
        } else {
            String cRm = backend.removeCmd(e.name);
            b.setPositiveButton("卸载", (d, w) -> launchPkgAction(inst, "卸载 " + e.name, cRm, cRm));
        }
        AlertDialog dlg = b.create();
        dlg.setOnDismissListener(d -> {
            if (infoTask != null) { infoTask.cancel(main); infoTask = null; }
        });
        dlg.show();

        if (infoTask != null) infoTask.cancel(main);
        if (e.isAur) {
            infoTask = runHttpQuery(inst, PackageLogic.aurInfoUrl(Distro.getAurUrl(this), e.name), (rc, body, truncated, timedOut) -> {
                infoTask = null;
                if (!dlg.isShowing()) return;
                if (timedOut) bodyTv.setText("读取 AUR 详情超时");
                else if (rc != 0) bodyTv.setText(body);
                else bodyTv.setText(formatAurInfo(body, e));
            });
        } else {
            infoTask = runPipeQuery(inst, backend.infoCmd(e.name), (rc, body, truncated, timedOut) -> {
                infoTask = null;
                if (!dlg.isShowing()) return;
                if (timedOut) bodyTv.setText("读取详情超时");
                else if (!body.trim().isEmpty()) bodyTv.setText(body.trim());
                else bodyTv.setText("无法读取详情（退出码 " + rc + "）");
            });
        }
    }

    private void confirmSync(Instance ignored) {
        Instance inst = InstanceStore.find(this, instanceId);
        if (inst == null) return;
        boolean archCn = isArchlinuxcnActive(inst);
        String cmd = PackageLogic.syncSourcesCmd(backend.id(), archCn);
        String msg = archCn
            ? "将在终端强制刷新索引并更新软件源（pacman -Syyu）；检测到 [archlinuxcn]，如尚未安装 archlinuxcn-keyring 将自动初始化密钥环并引导导入。"
            : ("将在终端中执行：\n" + cmd
                + "\n\n使用 -Syyu 强制刷新本地索引并更新系统，可避免切换镜像或旧索引导致的 404 与库版本不匹配。"
                + "\n首次使用 Arch Linux ARM 若提示签名/keyring 错误，请在终端运行：pacman-key --init && pacman-key --populate archlinuxarm");
        if (!inst.fakeRoot) msg += "\n\n提示：当前实例未开启 fake-root，可能需要先在实例设置中开启。";
        new AlertDialog.Builder(this)
            .setTitle("同步并更新软件源")
            .setMessage(msg)
            .setPositiveButton("在终端执行", (d, w) -> launchSyncSources(this, inst, backend.id(), () -> pendingRefresh = true))
            .setNegativeButton("取消", null)
            .show();
    }

    private void launchPkgAction(Instance inst, String title, String displayLabel, String cmd) {
        if (!inst.fakeRoot) {
            new AlertDialog.Builder(this)
                .setTitle("未开启 fake-root")
                .setMessage("当前实例未开启 fake-root，执行 " + displayLabel + " 可能因权限不足失败。仍要继续吗？")
                .setPositiveButton("继续", (d, w) -> openTerminalCmd(inst, title, displayLabel, cmd))
                .setNegativeButton("取消", null)
                .show();
            return;
        }
        openTerminalCmd(inst, title, displayLabel, cmd);
    }

    private void openTerminalCmd(Instance inst, String title, String displayLabel, String cmd) {
        pendingRefresh = true;
        AppCatalog.invalidate(inst.id);
        Intent i = new Intent(this, TerminalActivity.class);
        i.putExtra(TerminalActivity.EXTRA_INSTANCE_ID, inst.id);
        i.putExtra(TerminalActivity.EXTRA_TITLE, title);
        i.putExtra(TerminalActivity.EXTRA_CMD, PackageLogic.wrapInteractiveCmd(displayLabel, cmd));
        i.putExtra(TerminalActivity.EXTRA_INVALIDATE_APPS, true);
        startActivity(i);
    }

    private PipeTask runHttpQuery(Instance inst, String url, QueryCallback cb) {
        PipeTask task = new PipeTask();
        AtomicBoolean timedOut = new AtomicBoolean(false);
        Context app = getApplicationContext();
        Proxy proxy = Distro.parseProxy(inst.effectiveProxy(this));

        task.timeoutCb = () -> {
            timedOut.set(true);
            task.cancel(main);
            if (!isDestroyed()) cb.onDone(-1, "", false, true);
        };
        main.postDelayed(task.timeoutCb, QUERY_TIMEOUT_MS);

        Thread t = new Thread(() -> {
            try {
                String body = Distro.httpGetString(app, url, proxy, MAX_QUERY_BYTES, c -> {
                    task.conn.set(c);
                    if (task.cancelled.get()) c.disconnect();
                });
                main.removeCallbacks(task.timeoutCb);
                main.post(() -> {
                    if (!task.cancelled.get() && !timedOut.get()) cb.onDone(0, body, false, false);
                });
            } catch (Throwable e) {
                main.removeCallbacks(task.timeoutCb);
                String msg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                main.post(() -> {
                    if (!task.cancelled.get() && !timedOut.get()) cb.onDone(-1, msg, false, false);
                });
            }
        }, "AurQuery");
        t.setDaemon(true);
        t.start();
        return task;
    }

    private List<PackageLogic.PkgEntry> parseAurSearch(String json, String[] errOut) {
        List<PackageLogic.PkgEntry> out = new ArrayList<>();
        try {
            JSONObject root = new JSONObject(json);
            if ("error".equals(root.optString("type"))) {
                String err = root.optString("error", "AUR 返回错误");
                if (err.toLowerCase(Locale.ROOT).contains("too many")) err = "匹配结果过多，请输入更精确的关键词";
                errOut[0] = err;
                return out;
            }
            JSONArray arr = root.optJSONArray("results");
            if (arr == null) return out;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                String name = o.optString("Name", "");
                String base = o.optString("PackageBase", name);
                if (!PackageLogic.isValidPkgName(name) || !PackageLogic.isValidPkgName(base)) continue;
                String ver = o.optString("Version", "");
                String desc = o.isNull("Description") ? "" : o.optString("Description", "");
                int votes = o.optInt("NumVotes", 0);
                boolean ood = !o.isNull("OutOfDate") && o.optLong("OutOfDate", 0L) > 0L;
                String iv = installedMap.get(name);
                out.add(new PackageLogic.PkgEntry("aur", name, ver, desc, iv != null, iv != null ? iv : "", "",
                    base, votes, ood, true));
            }
            out.sort((a, b) -> {
                if (a.votes != b.votes) return Integer.compare(b.votes, a.votes);
                return a.name.compareToIgnoreCase(b.name);
            });
        } catch (Throwable t) {
            errOut[0] = "解析 AUR 响应失败：" + t.getMessage();
        }
        return out;
    }

    private static String formatAurInfo(String json, PackageLogic.PkgEntry fallback) {
        try {
            JSONObject root = new JSONObject(json);
            if ("error".equals(root.optString("type"))) return root.optString("error", "AUR 返回错误");
            JSONArray arr = root.optJSONArray("results");
            if (arr == null || arr.length() == 0) return "未找到 AUR 详情";
            JSONObject o = arr.getJSONObject(0);
            StringBuilder sb = new StringBuilder();
            appendInfo(sb, "名称", o.optString("Name", fallback.name));
            appendInfo(sb, "版本", o.optString("Version", fallback.version));
            appendInfo(sb, "PkgBase", o.optString("PackageBase", fallback.pkgBase));
            appendInfo(sb, "描述", o.isNull("Description") ? "" : o.optString("Description", ""));
            appendInfo(sb, "维护者", o.isNull("Maintainer") ? "无（孤儿包）" : o.optString("Maintainer", ""));
            appendInfo(sb, "投票", String.valueOf(o.optInt("NumVotes", fallback.votes)));
            if (!o.isNull("OutOfDate") && o.optLong("OutOfDate", 0L) > 0L) appendInfo(sb, "状态", "已标记过期（Out of Date）");
            appendInfo(sb, "主页", o.isNull("URL") ? "" : o.optString("URL", ""));
            appendInfo(sb, "许可证", joinJsonArray(o.optJSONArray("License")));
            appendInfo(sb, "依赖", joinJsonArray(o.optJSONArray("Depends")));
            appendInfo(sb, "构建依赖", joinJsonArray(o.optJSONArray("MakeDepends")));
            appendInfo(sb, "可选依赖", joinJsonArray(o.optJSONArray("OptDepends")));
            sb.append("\n提示：AUR 包来自社区，将在终端拉取 PKGBUILD 供你查看后再通过 makepkg 构建；部分仅支持 x86_64 的包无法在 ARM 设备运行。");
            return sb.toString();
        } catch (Throwable t) {
            return "解析详情失败：" + t.getMessage();
        }
    }

    private static void appendInfo(StringBuilder sb, String k, String v) {
        if (v != null && !v.isEmpty()) sb.append(k).append(" : ").append(v).append('\n');
    }

    private static String joinJsonArray(JSONArray arr) {
        if (arr == null || arr.length() == 0) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < arr.length(); i++) {
            String s = arr.optString(i, "");
            if (s.isEmpty()) continue;
            if (sb.length() > 0) sb.append(", ");
            sb.append(s);
        }
        return sb.toString();
    }

    private PipeTask runPipeQuery(Instance inst, String cmd, QueryCallback cb) {
        PipeTask task = new PipeTask();
        AtomicBoolean timedOut = new AtomicBoolean(false);
        String lkernel = getApplicationInfo().nativeLibraryDir + "/liblkernel.so";
        String[] binds = LinuxService.sessionBinds(inst.id);
        if (binds == null) binds = inst.effectiveBinds(this);
        String[] finalBinds = binds;
        String wrapped = PackageLogic.wrapQueryCmd(cmd);

        task.timeoutCb = () -> {
            timedOut.set(true);
            task.cancel(main);
            if (!isDestroyed()) cb.onDone(-1, "", false, true);
        };
        main.postDelayed(task.timeoutCb, QUERY_TIMEOUT_MS);

        Thread t = new Thread(() -> {
            int[] pair = PtyBridge.spawnPipe(lkernel, inst.rootfsPath, inst.shell, wrapped, finalBinds, inst.fakeRoot);
            if (pair == null || pair.length < 2 || pair[0] < 0) {
                main.removeCallbacks(task.timeoutCb);
                main.post(() -> {
                    if (!task.cancelled.get() && !timedOut.get()) cb.onDone(-1, "error: 无法启动客体查询进程", false, false);
                });
                return;
            }
            int fd = pair[0], childPid = pair[1];
            task.pid.set(childPid);
            if (task.cancelled.get()) task.cancel(null);

            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            boolean truncated = false;
            int n;
            while ((n = PtyBridge.readFd(fd, buf)) > 0) {
                if (baos.size() < MAX_QUERY_BYTES) {
                    int keep = Math.min(n, MAX_QUERY_BYTES - baos.size());
                    baos.write(buf, 0, keep);
                } else {
                    truncated = true;
                    break;
                }
            }
            PtyBridge.closeFd(fd);
            int killPid = truncated ? task.pid.getAndSet(-1) : -1;
            if (killPid > 0) PtyBridge.killGroup(killPid, false);
            task.pid.set(-1);
            int rc = PtyBridge.waitPid(childPid);
            main.removeCallbacks(task.timeoutCb);

            if (task.cancelled.get() || timedOut.get()) return;
            String body = PackageLogic.extractQueryBody(new String(baos.toByteArray(), StandardCharsets.UTF_8));
            boolean finalTrunc = truncated;
            main.post(() -> {
                if (!task.cancelled.get() && !timedOut.get()) cb.onDone(rc, body, finalTrunc, false);
            });
        }, "PkgQuery");
        t.setDaemon(true);
        t.start();
        return task;
    }

    private void hideKeyboard() {
        InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
        if (imm != null && searchEt != null) imm.hideSoftInputFromWindow(searchEt.getWindowToken(), 0);
    }

    private int dp(float v) { return UiKit.dp(this, v); }
}
