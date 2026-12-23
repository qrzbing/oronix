package today.honkai.oronix;

import android.app.Activity;
import android.app.ActivityManager;
import android.content.Context;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Insets;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

public final class TerminalActivity extends Activity {
    static final String EXTRA_INSTANCE_ID = "instance_id";
    static final String EXTRA_APP_KEY = "app_key";

    static final class DedicatedTerminalInfo {
        final int termId;
        final String instanceId;
        final String appKey;
        final String title;
        final int pid;

        DedicatedTerminalInfo(int termId, String instanceId, String appKey, String title, int pid) {
            this.termId = termId;
            this.instanceId = instanceId != null ? instanceId : "";
            this.appKey = appKey != null ? appKey : "";
            this.title = title != null ? title : "";
            this.pid = pid;
        }
    }

    private static final class DedicatedEntry {
        final int termId;
        final String instanceId;
        final String appKey;
        final String title;
        final Uri intentData;
        final WeakReference<TerminalActivity> ref;
        volatile int pid;
        volatile boolean exited;

        DedicatedEntry(int termId, String instanceId, String appKey, String title, Uri intentData, TerminalActivity act) {
            this.termId = termId;
            this.instanceId = instanceId;
            this.appKey = appKey;
            this.title = title;
            this.intentData = intentData;
            this.ref = new WeakReference<>(act);
        }
    }

    private static final class SharedEntry {
        final String instanceId;
        final WeakReference<TerminalActivity> ref;

        SharedEntry(String instanceId, TerminalActivity act) {
            this.instanceId = instanceId;
            this.ref = new WeakReference<>(act);
        }
    }

    private static final AtomicInteger NEXT_TERM_ID = new AtomicInteger(1);
    private static final List<DedicatedEntry> DEDICATED_TERMS = new ArrayList<>();
    private static final List<SharedEntry> SHARED_TERMS = new ArrayList<>();

    static Intent buildDedicatedIntent(Context ctx, String instId, String appKey) {
        int seq = NEXT_TERM_ID.getAndIncrement();
        Intent ti = new Intent(ctx, TerminalActivity.class);
        ti.setData(Uri.parse("oronix-term://app/" + Uri.encode(instId) + "/" + Uri.encode(appKey) + "/" + seq));
        ti.putExtra(EXTRA_INSTANCE_ID, instId);
        ti.putExtra(EXTRA_APP_KEY, appKey);
        ti.addFlags(Intent.FLAG_ACTIVITY_NEW_DOCUMENT
            | Intent.FLAG_ACTIVITY_MULTIPLE_TASK
            | Intent.FLAG_ACTIVITY_NEW_TASK);
        return ti;
    }

    private static boolean isAlive(TerminalActivity a) {
        return a != null && !a.isFinishing() && !a.isDestroyed();
    }

    static List<DedicatedTerminalInfo> listDedicatedTerminals(String instIdFilter) {
        List<DedicatedTerminalInfo> out = new ArrayList<>();
        synchronized (DEDICATED_TERMS) {
            for (Iterator<DedicatedEntry> it = DEDICATED_TERMS.iterator(); it.hasNext(); ) {
                DedicatedEntry e = it.next();
                TerminalActivity act = e.ref.get();
                if (!isAlive(act)) {
                    it.remove();
                    continue;
                }
                if (e.exited) continue;
                if (instIdFilter != null && !instIdFilter.isEmpty() && !instIdFilter.equals(e.instanceId)) continue;
                out.add(new DedicatedTerminalInfo(e.termId, e.instanceId, e.appKey, e.title, e.pid));
            }
        }
        return out;
    }

    static int[] dedicatedTerminalPids() {
        List<Integer> pids = new ArrayList<>();
        synchronized (DEDICATED_TERMS) {
            for (Iterator<DedicatedEntry> it = DEDICATED_TERMS.iterator(); it.hasNext(); ) {
                DedicatedEntry e = it.next();
                if (!isAlive(e.ref.get())) {
                    it.remove();
                    continue;
                }
                if (!e.exited && e.pid > 0) pids.add(e.pid);
            }
        }
        int[] out = new int[pids.size()];
        for (int i = 0; i < pids.size(); i++) out[i] = pids.get(i);
        return out;
    }

    @SuppressWarnings("deprecation")
    private static boolean moveActivityTaskToFront(Activity fg, Activity target) {
        if (fg == null || !isAlive(target instanceof TerminalActivity ? (TerminalActivity) target : null)) return false;
        try {
            ActivityManager am = (ActivityManager) fg.getSystemService(Context.ACTIVITY_SERVICE);
            int tid = target.getTaskId();
            if (am != null && tid > 0) {
                for (ActivityManager.AppTask task : am.getAppTasks()) {
                    ActivityManager.RecentTaskInfo info = task.getTaskInfo();
                    int id = info != null ? (Build.VERSION.SDK_INT >= 29 ? info.taskId : info.id) : -1;
                    if (id == tid) {
                        task.moveToFront();
                        return true;
                    }
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    static boolean bringTerminalToFront(Activity fg, String instId, int termId) {
        if (fg == null || fg.isFinishing() || fg.isDestroyed()) return false;
        if (termId > 0) {
            DedicatedEntry found = null;
            TerminalActivity target = null;
            synchronized (DEDICATED_TERMS) {
                for (Iterator<DedicatedEntry> it = DEDICATED_TERMS.iterator(); it.hasNext(); ) {
                    DedicatedEntry e = it.next();
                    TerminalActivity act = e.ref.get();
                    if (!isAlive(act)) { it.remove(); continue; }
                    if (e.termId == termId) { found = e; target = act; break; }
                }
            }
            if (target == null) return false;
            if (target == fg) return true;
            if (moveActivityTaskToFront(fg, target)) return true;
            try {
                Intent i = new Intent(fg, TerminalActivity.class);
                if (found.intentData != null) i.setData(found.intentData);
                i.putExtra(EXTRA_INSTANCE_ID, found.instanceId);
                i.putExtra(EXTRA_APP_KEY, found.appKey);
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_DOCUMENT
                    | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                    | Intent.FLAG_ACTIVITY_NEW_TASK);
                fg.startActivity(i);
                return true;
            } catch (Throwable ignored) {
                return false;
            }
        }
        if (instId == null || instId.isEmpty()) return false;
        TerminalActivity shared = null;
        synchronized (SHARED_TERMS) {
            for (Iterator<SharedEntry> it = SHARED_TERMS.iterator(); it.hasNext(); ) {
                SharedEntry e = it.next();
                TerminalActivity act = e.ref.get();
                if (!isAlive(act)) { it.remove(); continue; }
                if (instId.equals(e.instanceId)) shared = act;
            }
        }
        if (shared != null) {
            if (shared == fg) return true;
            if (shared.getTaskId() != fg.getTaskId() && moveActivityTaskToFront(fg, shared)) return true;
        }
        try {
            Intent i = new Intent(fg, TerminalActivity.class);
            i.putExtra(EXTRA_INSTANCE_ID, instId);
            if (shared != null) i.addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
            fg.startActivity(i);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    static void closeSharedTerminalUi(String instId) {
        if (instId == null || instId.isEmpty()) return;
        List<TerminalActivity> targets = new ArrayList<>();
        synchronized (SHARED_TERMS) {
            for (Iterator<SharedEntry> it = SHARED_TERMS.iterator(); it.hasNext(); ) {
                SharedEntry e = it.next();
                TerminalActivity act = e.ref.get();
                if (!isAlive(act)) { it.remove(); continue; }
                if (instId.equals(e.instanceId)) targets.add(act);
            }
        }
        for (TerminalActivity act : targets) {
            act.runOnUiThread(() -> {
                if (!act.isFinishing() && !act.isDestroyed()) act.finish();
            });
        }
    }

    static void notifySharedTerminalSigkill(String instId, ReliabilityMonitor.Incident inc) {
        if (instId == null || instId.isEmpty() || inc == null) return;
        List<TerminalActivity> targets = new ArrayList<>();
        synchronized (SHARED_TERMS) {
            for (Iterator<SharedEntry> it = SHARED_TERMS.iterator(); it.hasNext(); ) {
                SharedEntry e = it.next();
                TerminalActivity act = e.ref.get();
                if (!isAlive(act)) { it.remove(); continue; }
                if (instId.equals(e.instanceId)) targets.add(act);
            }
        }
        for (TerminalActivity act : targets) {
            act.runOnUiThread(() -> {
                if (!act.isFinishing() && !act.isDestroyed()) act.showSigkillBanner(inc);
            });
        }
    }

    static boolean closeDedicatedTerminal(int termId) {
        if (termId <= 0) return false;
        DedicatedEntry removed = null;
        synchronized (DEDICATED_TERMS) {
            for (Iterator<DedicatedEntry> it = DEDICATED_TERMS.iterator(); it.hasNext(); ) {
                DedicatedEntry e = it.next();
                if (e.termId == termId) {
                    removed = e;
                    it.remove();
                    break;
                }
            }
        }
        if (removed == null) return false;
        removed.exited = true;
        TerminalActivity act = removed.ref.get();
        if (isAlive(act)) {
            act.runOnUiThread(act::closeFromManager);
        }
        LinuxService.notifyStateChanged();
        return true;
    }

    private WebView webView;
    private TextView titleView;
    private TextView statusView;
    private LinearLayout sigkillBannerHost;
    private TextView ctrlBtn;
    private boolean ctrlSticky;

    /* Dedicated one-off PTY for Terminal=true desktop apps */
    private int dedicatedFd = -1;
    private int dedicatedPid = -1;
    private TermServer dedicatedServer;
    private final AtomicBoolean dedicatedCleaned = new AtomicBoolean(false);
    private final AtomicBoolean dedicatedReaped = new AtomicBoolean(false);
    private volatile boolean dedicatedUserStopped;
    private String dedicatedLabel = "";
    private DedicatedEntry dedicatedEntry;
    private SharedEntry sharedEntry;
    private String instanceId;
    private String appKey;

    @SuppressWarnings("deprecation")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setTheme(R.style.Theme_Oronix_Dark);
        Window w = getWindow();
        if (w != null) {
            w.setStatusBarColor(0xFF161B22);
            w.setNavigationBarColor(0xFF161B22);
            if (Build.VERSION.SDK_INT >= 30) {
                w.getDecorView().post(() -> {
                    WindowInsetsController c = w.getInsetsController();
                    if (c != null) {
                        c.setSystemBarsAppearance(0,
                            WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                            | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS);
                    }
                });
            }
        }

        instanceId = getIntent() != null ? getIntent().getStringExtra(EXTRA_INSTANCE_ID) : null;
        appKey = getIntent() != null ? getIntent().getStringExtra(EXTRA_APP_KEY) : null;
        Instance inst = InstanceStore.find(this, instanceId);
        if (inst == null) {
            Toast.makeText(this, I18n.t(S.common_instance_not_found), Toast.LENGTH_SHORT).show();
            finish();
            return;
        }
        AppCatalog.LinuxApp app = (appKey != null && !appKey.isEmpty()) ? AppCatalog.findApp(inst, appKey) : null;
        if (app != null) WaylandServer.applyOrientation(this, inst.effectiveAppOrientation(app.key), false);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xFF0D1117);
        if (Build.VERSION.SDK_INT >= 30) {
            root.setOnApplyWindowInsetsListener((v, insets) -> {
                Insets ins = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.ime() | WindowInsets.Type.displayCutout());
                v.setPadding(ins.left, ins.top, ins.right, ins.bottom);
                return WindowInsets.CONSUMED;
            });
        } else {
            root.setFitsSystemWindows(true);
        }

        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackgroundColor(0xFF161B22);
        bar.setPadding(dp(8), dp(6), dp(12), dp(6));

        ImageView back = new ImageView(this);
        back.setImageResource(R.drawable.ic_back);
        back.setImageTintList(ColorStateList.valueOf(0xFFE6EDF3));
        back.setContentDescription(I18n.t(S.common_back));
        back.setPadding(dp(8), dp(8), dp(8), dp(8));
        back.setBackground(UiKit.rippleCircle(this, 0xFF30363D));
        back.setOnClickListener(v -> finish());
        back.setFocusable(false);
        bar.addView(back, new LinearLayout.LayoutParams(dp(38), dp(38)));

        titleView = UiKit.text(this, app != null ? app.name : inst.name, 15.5f, 0xFFE6EDF3, UiKit.SANS_MED);
        UiKit.ellipsizeSingle(titleView);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        tlp.setMarginStart(dp(6));
        bar.addView(titleView, tlp);

        statusView = UiKit.text(this, I18n.t(S.term_connecting), 12f, 0xFF8B949E, UiKit.SANS);
        bar.addView(statusView);

        root.addView(bar, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        sigkillBannerHost = new LinearLayout(this);
        sigkillBannerHost.setOrientation(LinearLayout.VERTICAL);
        sigkillBannerHost.setVisibility(View.GONE);
        root.addView(sigkillBannerHost, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        webView = new WebView(this);
        webView.setBackgroundColor(0xFF0D1117);
        WebSettings ws = webView.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(false);
        ws.setAllowFileAccess(false);
        ws.setCacheMode(WebSettings.LOAD_NO_CACHE);
        webView.setWebViewClient(new WebViewClient() {
            @Override public void onPageFinished(WebView view, String url) {
                view.requestFocus();
            }
        });
        root.addView(webView, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        root.addView(buildExtraKeysBar(), new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        setContentView(root);

        if (app != null) {
            Bitmap icon = AppCatalog.getCachedIcon(this, inst, app);
            if (icon == null) icon = AppCatalog.makeMonogram(app.name, 128);
            applyTaskDescription(app.name, icon);
            dedicatedLabel = app.name;
            int tid = NEXT_TERM_ID.getAndIncrement();
            dedicatedEntry = new DedicatedEntry(tid, inst.id, app.key, app.name,
                getIntent() != null ? getIntent().getData() : null, this);
            synchronized (DEDICATED_TERMS) { DEDICATED_TERMS.add(dedicatedEntry); }
            LinuxService.notifyStateChanged();
            startDedicatedScript(inst, AppCatalog.buildLaunchScript(this, inst, app));
        } else {
            sharedEntry = new SharedEntry(inst.id, this);
            synchronized (SHARED_TERMS) { SHARED_TERMS.add(sharedEntry); }
            LinuxService.ensureTerminal(this, inst.id, url -> {
                if (isFinishing() || isDestroyed()) return;
                if (url == null) {
                    statusView.setText(I18n.t(S.term_start_failed));
                    Toast.makeText(this, I18n.t(S.term_err_open_session), Toast.LENGTH_SHORT).show();
                } else {
                    statusView.setText(inst.id);
                    loadTerminalUrl(url);
                }
            });
        }
    }

    @SuppressWarnings("deprecation")
    private void applyTaskDescription(String label, Bitmap icon) {
        setTitle(label);
        if (icon != null) {
            if (Build.VERSION.SDK_INT >= 28) {
                setTaskDescription(new ActivityManager.TaskDescription(label, icon, 0xFF161B22));
            } else {
                setTaskDescription(new ActivityManager.TaskDescription(label, icon));
            }
        } else if (Build.VERSION.SDK_INT >= 28) {
            setTaskDescription(new ActivityManager.TaskDescription(label, null, 0xFF161B22));
        } else {
            setTaskDescription(new ActivityManager.TaskDescription(label));
        }
    }

    private void loadTerminalUrl(String baseUrl) {
        String sep = baseUrl.indexOf('?') >= 0 ? "&" : "?";
        webView.loadUrl(baseUrl + sep + "closed=" + Uri.encode(I18n.t(S.term_session_closed)));
    }

    private void startDedicatedScript(Instance inst, String script) {
        ReliabilityMonitor.maybeWarnHeavyWorkload(this);
        LinuxService.ensureInstanceRunning(this, inst.id, ok -> {
            if (isFinishing() || isDestroyed()) return;
            if (!ok && !LinuxService.isRunning(inst.id)) {
                if (dedicatedEntry != null) dedicatedEntry.exited = true;
                LinuxService.notifyStateChanged();
                statusView.setText(I18n.t(S.term_start_failed));
                Toast.makeText(this, I18n.t(S.term_err_open_instance), Toast.LENGTH_SHORT).show();
                return;
            }
            try {
                String[] binds = LinuxService.sessionBinds(inst.id);
                if (binds == null) binds = Distro.withSharedNixBind(this, inst.rootfsDir(), inst.effectiveBinds(this));
                String lkernel = getApplicationInfo().nativeLibraryDir + "/liblkernel.so";
                int[] res = PtyBridge.spawn(lkernel, inst.rootfsPath, inst.shell, script, binds, inst.fakeRoot, inst.effectiveUsername(), 80, 24);
                if (res == null || res.length < 2 || res[0] < 0) {
                    if (dedicatedEntry != null) dedicatedEntry.exited = true;
                    LinuxService.notifyStateChanged();
                    statusView.setText(I18n.t(S.term_start_failed));
                    return;
                }
                dedicatedFd = res[0];
                dedicatedPid = res[1];
                dedicatedReaped.set(false);
                dedicatedUserStopped = false;
                final int pid = dedicatedPid;
                final DedicatedEntry entry = dedicatedEntry;
                if (entry != null) entry.pid = dedicatedPid;
                final TermServer ts = new TermServer(getAssets(), dedicatedFd);
                dedicatedServer = ts;
                final String srcLabel = !dedicatedLabel.isEmpty() ? dedicatedLabel : I18n.t(S.rel_src_terminal);
                ts.setOnExit(() -> {
                    if (entry != null) entry.exited = true;
                    long detailed = (dedicatedReaped.compareAndSet(false, true) && pid > 0)
                        ? PtyBridge.waitPidDetailed(pid) : 0L;
                    int rc = PtyBridge.exitCodeOf(detailed);
                    boolean userStop = dedicatedUserStopped || ReliabilityMonitor.wasRecentlyUserKilled(pid);
                    ReliabilityMonitor.Incident inc = null;
                    if (rc == 137 && !userStop) {
                        inc = ReliabilityMonitor.recordSigkill(
                            getApplicationContext(), srcLabel, inst.id, detailed, true, false, ts.recentTextTail(2048));
                    }
                    LinuxService.notifyStateChanged();
                    final ReliabilityMonitor.Incident finalInc = inc;
                    runOnUiThread(() -> {
                        if (isFinishing() || isDestroyed()) return;
                        statusView.setText(I18n.t(S.term_exited));
                        if (finalInc != null && finalInc.diagnosis.verdict != ReliabilityLogic.Verdict.USER_STOPPED) {
                            showSigkillBanner(finalInc);
                        }
                    });
                });
                LinuxService.notifyStateChanged();
                statusView.setText(inst.id);
                loadTerminalUrl(dedicatedServer.pageUrl());
            } catch (Throwable t) {
                if (dedicatedEntry != null) dedicatedEntry.exited = true;
                LinuxService.notifyStateChanged();
                statusView.setText(I18n.t(S.term_start_failed_detail, t.getMessage()));
            }
        });
    }

    private void showSigkillBanner(ReliabilityMonitor.Incident inc) {
        if (sigkillBannerHost == null || inc == null || isFinishing() || isDestroyed()) return;
        sigkillBannerHost.removeAllViews();

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackground(UiKit.roundRectStroke(this, 0xFF2B1818, 0xFFF87171, 1f, 12f));
        box.setPadding(dp(12), dp(10), dp(12), dp(10));

        TextView msg = UiKit.text(this, ReliabilityUi.terminalBannerText(inc), 13f, 0xFFFEE2E2, UiKit.SANS_MED);
        box.addView(msg);

        LinearLayout btns = new LinearLayout(this);
        btns.setOrientation(LinearLayout.HORIZONTAL);
        btns.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout guideBtn = UiKit.tonalButton(this, I18n.t(S.rel_btn_fix_guide), 0,
            0xFF4C1D1D, 0xFFFECACA, 0xFF6B2424);
        guideBtn.setMinimumHeight(dp(32));
        guideBtn.setPadding(dp(12), dp(5), dp(12), dp(5));
        guideBtn.setOnClickListener(v -> ReliabilityUi.showSigkillDialog(
            this, new UiKit.Palette(true), inc, () -> sigkillBannerHost.setVisibility(View.GONE)));
        btns.addView(guideBtn);

        LinearLayout dismissBtn = UiKit.tonalButton(this, I18n.t(S.rel_btn_dismiss), 0,
            0xFF21262D, 0xFF9CA3AF, 0xFF30363D);
        dismissBtn.setMinimumHeight(dp(32));
        dismissBtn.setPadding(dp(12), dp(5), dp(12), dp(5));
        dismissBtn.setOnClickListener(v -> {
            ReliabilityMonitor.acknowledgeIncident(inc.id);
            sigkillBannerHost.setVisibility(View.GONE);
        });
        btns.addView(dismissBtn, UiKit.lpWrap(this, 8, 0, 0, 0));

        box.addView(btns, UiKit.lpMatchWrap(this, 8, 0));

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(dp(8), dp(6), dp(8), dp(4));
        sigkillBannerHost.addView(box, lp);
        sigkillBannerHost.setVisibility(View.VISIBLE);
    }

    private void cleanupDedicated() {
        if (!dedicatedCleaned.compareAndSet(false, true)) return;
        dedicatedUserStopped = true;
        TermServer ts = dedicatedServer;
        int pid = dedicatedPid;
        int fd = dedicatedFd;
        if (pid > 0) ReliabilityMonitor.markUserKilledPid(pid);
        dedicatedServer = null;
        dedicatedPid = -1;
        dedicatedFd = -1;
        if (ts == null && pid <= 0 && fd < 0) return;
        Thread t = new Thread(() -> {
            if (ts != null) ts.close();
            boolean reapHere = dedicatedReaped.compareAndSet(false, true);
            if (pid > 0) PtyBridge.killGroup(pid, reapHere);
            if (fd >= 0) PtyBridge.closeFd(fd);
        }, "CloseDedicatedTerm");
        t.setDaemon(true);
        t.start();
    }

    private void closeFromManager() {
        cleanupDedicated();
        if (!isFinishing() && !isDestroyed()) finishAndRemoveTask();
    }

    @Override
    protected void onResume() {
        super.onResume();
        WaylandServer.setForeground(this, true);
    }

    @Override
    protected void onPause() {
        WaylandServer.setForeground(this, false);
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        boolean hadDedicated = false;
        if (dedicatedEntry != null) {
            dedicatedEntry.exited = true;
            synchronized (DEDICATED_TERMS) { hadDedicated = DEDICATED_TERMS.remove(dedicatedEntry); }
            dedicatedEntry = null;
        }
        if (sharedEntry != null) {
            synchronized (SHARED_TERMS) { SHARED_TERMS.remove(sharedEntry); }
            sharedEntry = null;
        }
        cleanupDedicated();
        if (webView != null) {
            try {
                if (webView.getParent() instanceof ViewGroup) {
                    ((ViewGroup) webView.getParent()).removeView(webView);
                }
                webView.stopLoading();
                webView.loadUrl("about:blank");
                webView.onPause();
                webView.removeAllViews();
                webView.destroy();
            } catch (Throwable ignored) {}
            webView = null;
        }
        if (hadDedicated) LinuxService.notifyStateChanged();
        super.onDestroy();
    }

    private HorizontalScrollView buildExtraKeysBar() {
        HorizontalScrollView hsv = new HorizontalScrollView(this);
        hsv.setHorizontalScrollBarEnabled(false);
        hsv.setBackgroundColor(0xFF161B22);
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(dp(6), dp(5), dp(6), dp(5));

        String[][] keys = {
            {"ESC", "\\x1b"}, {"TAB", "\\t"}, {"CTRL", "CTRL"},
            {"C-c", "\\x03"}, {"C-d", "\\x04"}, {"C-l", "\\x0c"},
            {"↑", "\\x1b[A"}, {"↓", "\\x1b[B"}, {"←", "\\x1b[D"}, {"→", "\\x1b[C"},
            {"|", "|"}, {"/", "/"}, {"-", "-"}, {"~", "~"}
        };
        for (String[] k : keys) {
            TextView b = UiKit.text(this, k[0], 12.5f, Color.WHITE, UiKit.SANS_MED);
            b.setGravity(Gravity.CENTER);
            b.setBackground(UiKit.rippleRound(this, 0xFF21262D, 0xFF30363D, 8f));
            b.setPadding(dp(12), dp(7), dp(12), dp(7));
            b.setClickable(true);
            b.setFocusable(false);
            if ("CTRL".equals(k[1])) {
                ctrlBtn = b;
                b.setOnClickListener(v -> {
                    ctrlSticky = !ctrlSticky;
                    ctrlBtn.setBackground(UiKit.rippleRound(this, ctrlSticky ? 0xFF2563EB : 0xFF21262D, 0xFF30363D, 8f));
                    webView.evaluateJavascript("window.setCtrlSticky && window.setCtrlSticky(" + ctrlSticky + ")", null);
                });
            } else {
                String seq = k[1];
                b.setOnClickListener(v -> sendKey(seq));
            }
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.setMarginEnd(dp(5));
            row.addView(b, lp);
        }
        hsv.addView(row);
        return hsv;
    }

    private void sendKey(String jsEscaped) {
        if (ctrlSticky && jsEscaped.length() == 1) {
            char c = Character.toUpperCase(jsEscaped.charAt(0));
            if (c >= '@' && c <= '_') jsEscaped = String.format("\\x%02x", (int) (c - '@'));
            ctrlSticky = false;
            if (ctrlBtn != null) ctrlBtn.setBackground(UiKit.rippleRound(this, 0xFF21262D, 0xFF30363D, 8f));
        }
        webView.evaluateJavascript("window.sendKey && window.sendKey('" + jsEscaped + "')", null);
    }

    private int dp(float v) { return UiKit.dp(this, v); }
}
