package today.honkai.oronix.platform;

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
import java.util.List;
import today.honkai.oronix.I18n;
import today.honkai.oronix.LinuxService;
import today.honkai.oronix.R;
import today.honkai.oronix.S;
import today.honkai.oronix.WaylandServer;
import today.honkai.oronix.distro.AppCatalog;
import today.honkai.oronix.distro.Instance;
import today.honkai.oronix.distro.InstanceStore;
import today.honkai.oronix.ui.UiKit;

/**
 * WebView terminal UI Activity for both shared per-instance terminals and dedicated CLI app
 * terminals ({@code Terminal=true}). All PTY / {@link TermServer} ownership and UI registries live
 * in {@link TerminalSessionManager} so Activity recreation never terminates running CLI processes.
 */
public final class TerminalActivity extends Activity {
    public static final String EXTRA_INSTANCE_ID = "instance_id";
    static final String EXTRA_APP_KEY = "app_key";
    static final String EXTRA_TERM_ID = "term_id";
    private static final String STATE_TERM_ID = "dedicated_term_id";

    public static final class DedicatedTerminalInfo {
        public final int termId;
        public final String instanceId;
        public final String appKey;
        public final String title;
        public final int pid;

        public DedicatedTerminalInfo(int termId, String instanceId, String appKey, String title, int pid) {
            this.termId = termId;
            this.instanceId = instanceId != null ? instanceId : "";
            this.appKey = appKey != null ? appKey : "";
            this.title = title != null ? title : "";
            this.pid = pid;
        }
    }

    public static Intent buildDedicatedIntent(Context ctx, String instId, String appKey) {
        int termId = TerminalSessionManager.allocateTermId();
        Intent ti = new Intent(ctx, TerminalActivity.class);
        ti.setData(Uri.parse("oronix-term://app/" + Uri.encode(instId) + "/" + Uri.encode(appKey) + "/" + termId));
        ti.putExtra(EXTRA_INSTANCE_ID, instId);
        ti.putExtra(EXTRA_APP_KEY, appKey);
        ti.putExtra(EXTRA_TERM_ID, termId);
        ti.addFlags(Intent.FLAG_ACTIVITY_NEW_DOCUMENT
            | Intent.FLAG_ACTIVITY_MULTIPLE_TASK
            | Intent.FLAG_ACTIVITY_NEW_TASK);
        return ti;
    }

    private static boolean isAlive(Activity a) {
        return a != null && !a.isFinishing() && !a.isDestroyed();
    }

    public static List<DedicatedTerminalInfo> listDedicatedTerminals(String instIdFilter) {
        return TerminalSessionManager.listDedicatedTerminals(instIdFilter);
    }

    static int[] dedicatedTerminalPids() {
        return TerminalSessionManager.dedicatedTerminalPids();
    }

    private static boolean moveActivityTaskToFront(Activity fg, Activity target) {
        if (fg == null || !isAlive(target)) return false;
        try {
            ActivityManager am = (ActivityManager) fg.getSystemService(Context.ACTIVITY_SERVICE);
            int tid = target.getTaskId();
            if (am != null && tid > 0) {
                for (ActivityManager.AppTask task : am.getAppTasks()) {
                    ActivityManager.RecentTaskInfo info = task.getTaskInfo();
                    int id = info != null ? info.taskId : -1;
                    if (id == tid) {
                        task.moveToFront();
                        return true;
                    }
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    public static boolean bringTerminalToFront(Activity fg, String instId, int termId) {
        if (fg == null || fg.isFinishing() || fg.isDestroyed()) return false;
        if (termId > 0) {
            TerminalSessionManager.DedicatedLaunchTarget found =
                TerminalSessionManager.findDedicatedForBringToFront(termId);
            if (found == null) return false;
            if (found.aliveActivity == fg) return true;
            if (found.aliveActivity != null && moveActivityTaskToFront(fg, found.aliveActivity)) return true;
            try {
                Intent i = new Intent(fg, TerminalActivity.class);
                if (found.intentData != null) i.setData(found.intentData);
                i.putExtra(EXTRA_INSTANCE_ID, found.instanceId);
                i.putExtra(EXTRA_APP_KEY, found.appKey);
                i.putExtra(EXTRA_TERM_ID, found.termId);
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
        Activity shared = TerminalSessionManager.findAliveSharedActivity(instId);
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
        TerminalSessionManager.closeSharedTerminalUi(instId);
    }

    static void notifySharedTerminalSigkill(String instId, ReliabilityMonitor.Incident inc) {
        TerminalSessionManager.notifySharedTerminalSigkill(instId, inc);
    }

    public static boolean closeDedicatedTerminal(int termId) {
        return TerminalSessionManager.closeDedicatedTerminal(termId);
    }

    private WebView webView;
    private TextView titleView;
    private TextView statusView;
    private LinearLayout sigkillBannerHost;
    private TextView ctrlBtn;
    private boolean ctrlSticky;

    private int dedicatedTermId;
    private TerminalSessionManager.DedicatedTerminalUi dedicatedUi;
    private TerminalSessionManager.SharedTerminalUi sharedUi;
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
            dedicatedTermId = resolveDedicatedTermId(savedInstanceState);
            dedicatedUi = createDedicatedUi(dedicatedTermId);
            Uri intentData = getIntent() != null ? getIntent().getData() : null;
            TerminalSessionManager.attachOrStartDedicated(this, dedicatedTermId, inst, app, intentData, dedicatedUi);
        } else {
            sharedUi = createSharedUi(inst.id);
            TerminalSessionManager.registerSharedUi(sharedUi);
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

    private int resolveDedicatedTermId(Bundle savedInstanceState) {
        if (savedInstanceState != null) {
            int saved = savedInstanceState.getInt(STATE_TERM_ID, 0);
            if (saved > 0) return saved;
        }
        Intent intent = getIntent();
        if (intent != null) {
            int extra = intent.getIntExtra(EXTRA_TERM_ID, 0);
            if (extra > 0) return extra;
            Uri data = intent.getData();
            if (data != null) {
                String last = data.getLastPathSegment();
                if (last != null) {
                    try {
                        int parsed = Integer.parseInt(last);
                        if (parsed > 0) return parsed;
                    } catch (NumberFormatException ignored) {}
                }
            }
        }
        return TerminalSessionManager.allocateTermId();
    }

    private TerminalSessionManager.SharedTerminalUi createSharedUi(String instId) {
        return new TerminalSessionManager.SharedTerminalUi() {
            @Override public String instanceId() { return instId; }
            @Override public Activity activity() { return TerminalActivity.this; }
            @Override public boolean isAlive() { return TerminalActivity.isAlive(TerminalActivity.this); }
            @Override public void closeUi() {
                runOnUiThread(() -> {
                    if (!isFinishing() && !isDestroyed()) finish();
                });
            }
            @Override public void onSigkill(ReliabilityMonitor.Incident inc) {
                runOnUiThread(() -> {
                    if (!isFinishing() && !isDestroyed()) showSigkillBanner(inc);
                });
            }
        };
    }

    private TerminalSessionManager.DedicatedTerminalUi createDedicatedUi(int tid) {
        return new TerminalSessionManager.DedicatedTerminalUi() {
            @Override public int termId() { return tid; }
            @Override public Activity activity() { return TerminalActivity.this; }
            @Override public boolean isAlive() { return TerminalActivity.isAlive(TerminalActivity.this); }
            @Override public void onReady(String instId, String pageUrl) {
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    statusView.setText(instId);
                    loadTerminalUrl(pageUrl);
                });
            }
            @Override public void onStartFailed(String statusText, String toastText) {
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    if (statusText != null) statusView.setText(statusText);
                    if (toastText != null) Toast.makeText(TerminalActivity.this, toastText, Toast.LENGTH_SHORT).show();
                });
            }
            @Override public void onExited(ReliabilityMonitor.Incident inc) {
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    statusView.setText(I18n.t(S.term_exited));
                    if (inc != null && inc.diagnosis.verdict != ReliabilityLogic.Verdict.USER_STOPPED) {
                        showSigkillBanner(inc);
                    }
                });
            }
            @Override public void closeFromManager() {
                runOnUiThread(() -> {
                    if (!isFinishing() && !isDestroyed()) finishAndRemoveTask();
                });
            }
        };
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        if (dedicatedTermId > 0) outState.putInt(STATE_TERM_ID, dedicatedTermId);
    }

    @SuppressWarnings("deprecation")
    private void applyTaskDescription(String label, Bitmap icon) {
        setTitle(label);
        setTaskDescription(new ActivityManager.TaskDescription(label, icon, 0xFF161B22));
    }

    private void loadTerminalUrl(String baseUrl) {
        if (webView == null || baseUrl == null) return;
        String sep = baseUrl.indexOf('?') >= 0 ? "&" : "?";
        webView.loadUrl(baseUrl + sep + "closed=" + Uri.encode(I18n.t(S.term_session_closed)));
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
        if (dedicatedUi != null && dedicatedTermId > 0) {
            boolean userClosing = isFinishing() && !isChangingConfigurations();
            TerminalSessionManager.detachDedicatedUi(dedicatedTermId, dedicatedUi, userClosing);
            dedicatedUi = null;
        }
        if (sharedUi != null) {
            TerminalSessionManager.unregisterSharedUi(sharedUi);
            sharedUi = null;
        }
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
        if (webView != null) {
            webView.evaluateJavascript("window.sendKey && window.sendKey('" + jsEscaped + "')", null);
        }
    }

    private int dp(float v) { return UiKit.dp(this, v); }
}
