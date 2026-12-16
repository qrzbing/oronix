package today.honkai.lgd;

import android.app.Activity;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Insets;
import android.os.Build;
import android.os.Bundle;
import android.util.TypedValue;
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

public final class TerminalActivity extends Activity {
    static final String EXTRA_INSTANCE_ID = "instance_id";
    static final String EXTRA_APP_KEY = "app_key";
    static final String EXTRA_CMD = "cmd";
    static final String EXTRA_TITLE = "title";
    static final String EXTRA_INVALIDATE_APPS = "invalidate_apps";

    private WebView webView;
    private TextView titleView;
    private TextView statusView;
    private TextView ctrlBtn;
    private boolean ctrlSticky;

    /* Dedicated one-off PTY for Terminal=true desktop apps */
    private int dedicatedFd = -1;
    private int dedicatedPid = -1;
    private TermServer dedicatedServer;
    private String instanceId;
    private String appKey;
    private boolean invalidateAppsOnExit;

    @SuppressWarnings("deprecation")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setTheme(R.style.Theme_Lgd_Dark);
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
        String extraCmd = getIntent() != null ? getIntent().getStringExtra(EXTRA_CMD) : null;
        String extraTitle = getIntent() != null ? getIntent().getStringExtra(EXTRA_TITLE) : null;
        invalidateAppsOnExit = getIntent() != null && getIntent().getBooleanExtra(EXTRA_INVALIDATE_APPS, false);
        Instance inst = InstanceStore.find(this, instanceId);
        if (inst == null) {
            Toast.makeText(this, "实例不存在", Toast.LENGTH_SHORT).show();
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
        back.setContentDescription("返回");
        back.setPadding(dp(8), dp(8), dp(8), dp(8));
        back.setBackground(UiKit.rippleCircle(this, 0xFF30363D));
        back.setOnClickListener(v -> finish());
        back.setFocusable(false);
        bar.addView(back, new LinearLayout.LayoutParams(dp(38), dp(38)));

        String hdr = (extraTitle != null && !extraTitle.isEmpty()) ? extraTitle : (app != null ? app.name : inst.name);
        titleView = UiKit.text(this, hdr, 15.5f, 0xFFE6EDF3, UiKit.SANS_MED);
        UiKit.ellipsizeSingle(titleView);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        tlp.setMarginStart(dp(6));
        bar.addView(titleView, tlp);

        statusView = UiKit.text(this, "连接中...", 12f, 0xFF8B949E, UiKit.SANS);
        bar.addView(statusView);

        root.addView(bar, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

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
            startDedicatedScript(inst, AppCatalog.buildLaunchScript(this, inst, app));
        } else if (extraCmd != null && !extraCmd.isEmpty()) {
            startDedicatedScript(inst, extraCmd);
        } else {
            LinuxService.ensureTerminal(this, inst.id, url -> {
                if (isFinishing() || isDestroyed()) return;
                if (url == null) {
                    statusView.setText("启动失败");
                    Toast.makeText(this, "无法启动终端会话", Toast.LENGTH_SHORT).show();
                } else {
                    statusView.setText(inst.id);
                    webView.loadUrl(url);
                }
            });
        }
    }

    private void startDedicatedScript(Instance inst, String script) {
        LinuxService.ensureTerminal(this, inst.id, url -> {
            if (isFinishing() || isDestroyed()) return;
            if (url == null && !LinuxService.isRunning(inst.id)) {
                statusView.setText("启动失败");
                Toast.makeText(this, "无法启动实例会话", Toast.LENGTH_SHORT).show();
                return;
            }
            try {
                String[] binds = LinuxService.sessionBinds(inst.id);
                if (binds == null) binds = inst.effectiveBinds(this);
                String lkernel = getApplicationInfo().nativeLibraryDir + "/liblkernel.so";
                int[] res = PtyBridge.spawn(lkernel, inst.rootfsPath, inst.shell, script, binds, inst.fakeRoot, 80, 24);
                if (res == null || res.length < 2 || res[0] < 0) {
                    statusView.setText("启动失败");
                    return;
                }
                dedicatedFd = res[0];
                dedicatedPid = res[1];
                dedicatedServer = new TermServer(getAssets(), dedicatedFd);
                dedicatedServer.setOnExit(() -> {
                    if (invalidateAppsOnExit) AppCatalog.invalidate(inst.id);
                    runOnUiThread(() -> statusView.setText("已退出"));
                });
                statusView.setText(inst.id);
                webView.loadUrl(dedicatedServer.pageUrl());
            } catch (Throwable t) {
                statusView.setText("启动失败: " + t.getMessage());
            }
        });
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
        if (invalidateAppsOnExit) AppCatalog.invalidate(instanceId);
        if (dedicatedServer != null) { dedicatedServer.close(); dedicatedServer = null; }
        if (dedicatedPid > 0) { PtyBridge.killGroup(dedicatedPid, true); dedicatedPid = -1; }
        if (dedicatedFd >= 0) { PtyBridge.closeFd(dedicatedFd); dedicatedFd = -1; }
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
