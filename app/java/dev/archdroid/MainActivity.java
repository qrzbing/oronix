package dev.archdroid;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.Settings;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.*;
import java.util.List;

public final class MainActivity extends Activity implements LinuxService.StateListener {
    private List<Distro> distros;
    private Spinner distroSpinner;
    private Button actionBtn;
    private Button resetBtn;
    private TextView statusText;
    private ProgressBar progressBar;
    private LinearLayout welcomeBox;
    private WebView webView;
    private HorizontalScrollView keyBar;

    private volatile boolean installing = false;
    private boolean ctrlSticky = false;
    private Button ctrlBtn;
    private String customTarUrl = "";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        distros = Distro.availableForDevice();

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.parseColor("#0d1117"));
        root.setFitsSystemWindows(true);

        /* --- Top Control Bar --- */
        LinearLayout topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setBackgroundColor(Color.parseColor("#161b22"));
        int pad = dp(8);
        topBar.setPadding(pad, pad, pad, pad);

        distroSpinner = new Spinner(this);
        ArrayAdapter<Distro> adapter = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item, distros);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        distroSpinner.setAdapter(adapter);
        distroSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> p, View v, int pos, long id) { refreshControls(); }
            @Override public void onNothingSelected(AdapterView<?> p) {}
        });
        topBar.addView(distroSpinner, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        actionBtn = makeButton("Install", "#238636");
        actionBtn.setOnClickListener(v -> onPrimaryAction());
        topBar.addView(actionBtn, marginParams(dp(6), 0, 0, 0));

        resetBtn = makeButton("Reset", "#30363d");
        resetBtn.setOnClickListener(v -> confirmReset());
        topBar.addView(resetBtn, marginParams(dp(4), 0, 0, 0));

        Button cfgBtn = makeButton("Cfg", "#30363d");
        cfgBtn.setOnClickListener(v -> showMirrorDialog());
        topBar.addView(cfgBtn, marginParams(dp(4), 0, 0, 0));

        Button helpBtn = makeButton("?", "#30363d");
        helpBtn.setOnClickListener(v -> showHelpDialog());
        topBar.addView(helpBtn, marginParams(dp(4), 0, 0, 0));

        root.addView(topBar, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        /* --- Progress & Status Strip --- */
        progressBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progressBar.setMax(100);
        progressBar.setVisibility(View.GONE);
        root.addView(progressBar, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(4)));

        statusText = new TextView(this);
        statusText.setTextColor(Color.parseColor("#8b949e"));
        statusText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        statusText.setPadding(dp(10), dp(4), dp(10), dp(4));
        statusText.setBackgroundColor(Color.parseColor("#161b22"));
        root.addView(statusText, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        /* --- Main Content (Welcome or Terminal WebView) --- */
        FrameLayout center = new FrameLayout(this);

        welcomeBox = new LinearLayout(this);
        welcomeBox.setOrientation(LinearLayout.VERTICAL);
        welcomeBox.setGravity(Gravity.CENTER);
        welcomeBox.setPadding(dp(24), dp(24), dp(24), dp(24));

        TextView title = new TextView(this);
        title.setText("ArchDroid  [" + Distro.deviceAbi() + "]");
        title.setTextColor(Color.parseColor("#e6edf3"));
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
        title.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        welcomeBox.addView(title);

        TextView desc = new TextView(this);
        desc.setText(
            "\nRuns unmodified Linux user space directly on Android's kernel:\n" +
            "• No root, no Termux, no proot/ptrace, no VM\n" +
            "• Selective in-process seccomp + userspace ELF64 loader\n\n" +
            "Pick a distro above, tap Install, then tap Start."
        );
        desc.setTextColor(Color.parseColor("#8b949e"));
        desc.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        welcomeBox.addView(desc);
        center.addView(welcomeBox, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        webView = new WebView(this);
        webView.setBackgroundColor(Color.parseColor("#0d1117"));
        WebSettings ws = webView.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(false);
        ws.setAllowFileAccess(false);
        ws.setCacheMode(WebSettings.LOAD_NO_CACHE);
        webView.setWebViewClient(new WebViewClient());
        webView.setVisibility(View.GONE);
        center.addView(webView, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        root.addView(center, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        /* --- Mobile Extra-Keys Bar --- */
        keyBar = buildExtraKeysBar();
        keyBar.setVisibility(View.GONE);
        root.addView(keyBar, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        setContentView(root);
        LinuxService.setListener(this);
        refreshControls();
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
        LinuxService.setListener(null);
        super.onDestroy();
    }

    private Distro selectedDistro() {
        if (distros.isEmpty()) return null;
        int idx = distroSpinner.getSelectedItemPosition();
        return (idx >= 0 && idx < distros.size()) ? distros.get(idx) : distros.get(0);
    }

    private void refreshControls() {
        Distro d = selectedDistro();
        boolean running = LinuxService.isSessionRunning();
        if (d == null) {
            actionBtn.setEnabled(false);
            statusText.setText("Unsupported CPU ABI: " + Distro.deviceAbi());
            return;
        }
        if (installing) {
            actionBtn.setEnabled(false);
            resetBtn.setEnabled(false);
            distroSpinner.setEnabled(false);
            return;
        }
        distroSpinner.setEnabled(!running);
        boolean installed = d.isInstalled(this);
        resetBtn.setEnabled(installed && !running);
        actionBtn.setEnabled(true);
        String srcTag = Distro.mirrorLabel(Distro.getMirror(this));
        String proxy = Distro.getProxy(this);
        if (!proxy.isEmpty()) srcTag += " via " + proxy;
        if (running) {
            actionBtn.setText("Stop");
            actionBtn.setBackgroundColor(Color.parseColor("#da3633"));
            statusText.setText("Running (" + LinuxService.currentDistroId() + ") • " + Distro.deviceAbi() + " • " + srcTag);
            welcomeBox.setVisibility(View.GONE);
            webView.setVisibility(View.VISIBLE);
            keyBar.setVisibility(View.VISIBLE);
        } else if (installed) {
            actionBtn.setText("Start");
            actionBtn.setBackgroundColor(Color.parseColor("#238636"));
            statusText.setText("Ready: " + d.label + " • " + Distro.deviceAbi() + " • " + srcTag);
            welcomeBox.setVisibility(View.VISIBLE);
            webView.setVisibility(View.GONE);
            keyBar.setVisibility(View.GONE);
        } else {
            actionBtn.setText("Install");
            actionBtn.setBackgroundColor(Color.parseColor("#1f6feb"));
            statusText.setText("Not installed: " + d.label + " • " + Distro.deviceAbi() + " • " + srcTag);
            welcomeBox.setVisibility(View.VISIBLE);
            webView.setVisibility(View.GONE);
            keyBar.setVisibility(View.GONE);
        }
    }

    private void onPrimaryAction() {
        Distro d = selectedDistro();
        if (d == null || installing) return;

        if (LinuxService.isSessionRunning()) {
            Intent stop = new Intent(this, LinuxService.class);
            stop.setAction(LinuxService.ACTION_STOP);
            startService(stop);
            return;
        }
        if (!d.isInstalled(this)) {
            startInstall(d);
            return;
        }
        Intent start = new Intent(this, LinuxService.class);
        start.setAction(LinuxService.ACTION_START);
        start.putExtra(LinuxService.EXTRA_DISTRO_ID, d.id);
        start.putExtra(LinuxService.EXTRA_DISTRO_LABEL, d.label);
        start.putExtra(LinuxService.EXTRA_ROOTFS, d.rootfsDir(this).getAbsolutePath());
        start.putExtra(LinuxService.EXTRA_SHELL, d.shell);
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(start);
        else startService(start);
    }

    private void startInstall(Distro d) {
        installing = true;
        progressBar.setProgress(0);
        progressBar.setVisibility(View.VISIBLE);
        refreshControls();

        new Thread(() -> {
            try {
                d.install(getApplicationContext(), customTarUrl, (msg, pct) -> runOnUiThread(() -> {
                    statusText.setText(msg);
                    progressBar.setProgress(pct);
                }));
                runOnUiThread(() -> {
                    installing = false;
                    progressBar.setVisibility(View.GONE);
                    refreshControls();
                });
            } catch (Throwable t) {
                runOnUiThread(() -> {
                    installing = false;
                    progressBar.setVisibility(View.GONE);
                    statusText.setText("Install failed: " + t.getMessage());
                    refreshControls();
                });
            }
        }, "Distro-Install").start();
    }

    private void confirmReset() {
        Distro d = selectedDistro();
        if (d == null || installing || LinuxService.isSessionRunning()) return;
        new AlertDialog.Builder(this)
            .setTitle("Delete " + d.label + "?")
            .setMessage("This removes its rootfs directory from app storage.")
            .setPositiveButton("Delete", (dlg, w) -> {
                installing = true;
                statusText.setText("Removing " + d.label + "...");
                refreshControls();
                new Thread(() -> {
                    Distro.deleteRecursive(d.rootfsDir(getApplicationContext()));
                    runOnUiThread(() -> {
                        installing = false;
                        refreshControls();
                    });
                }).start();
            })
            .setNegativeButton("Cancel", null)
            .show();
    }

    private void showMirrorDialog() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int p = dp(16);
        box.setPadding(p, dp(10), p, dp(4));

        TextView mLabel = new TextView(this);
        mLabel.setText("Mirror source (download + apk/apt/pacman):");
        box.addView(mLabel);

        final String[] mirrorKeys = { Distro.MIRROR_TUNA, Distro.MIRROR_BFSU, Distro.MIRROR_OFFICIAL };
        final String[] mirrorNames = { "Tsinghua TUNA (CN)", "BFSU (CN)", "Official Upstream" };
        Spinner mSpin = new Spinner(this);
        ArrayAdapter<String> ma = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item, mirrorNames);
        ma.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        mSpin.setAdapter(ma);
        String curM = Distro.getMirror(this);
        for (int i = 0; i < mirrorKeys.length; i++) {
            if (mirrorKeys[i].equals(curM)) mSpin.setSelection(i);
        }
        box.addView(mSpin);

        TextView pLabel = new TextView(this);
        pLabel.setText("\nHTTP Proxy (optional, e.g. 192.168.31.2:7890):");
        box.addView(pLabel);

        EditText pEdit = new EditText(this);
        pEdit.setHint("host:port (blank = direct)");
        pEdit.setSingleLine(true);
        pEdit.setText(Distro.getProxy(this));
        box.addView(pEdit);

        TextView uLabel = new TextView(this);
        uLabel.setText("\nCustom .tar.gz URL (optional, overrides mirror):");
        box.addView(uLabel);

        EditText uEdit = new EditText(this);
        uEdit.setHint("https://.../rootfs.tar.gz");
        uEdit.setSingleLine(true);
        uEdit.setText(customTarUrl);
        box.addView(uEdit);

        TextView bLabel = new TextView(this);
        bLabel.setText("\nBind mounts (host:guest, one per line; takes effect on next Start):");
        box.addView(bLabel);

        EditText bEdit = new EditText(this);
        bEdit.setHint(Distro.defaultBinds());
        bEdit.setMinLines(2);
        bEdit.setMaxLines(5);
        bEdit.setText(Distro.getBindsRaw(this));
        box.addView(bEdit);

        TextView gLabel = new TextView(this);
        gLabel.setText("\nVulkan ICD JSON (VK_DRIVER_FILES; blank = auto " + Distro.DEFAULT_VK_ICD + "):");
        box.addView(gLabel);

        EditText vkEdit = new EditText(this);
        vkEdit.setHint(Distro.DEFAULT_VK_ICD);
        vkEdit.setSingleLine(true);
        vkEdit.setText(Distro.getVkIcd(this));
        box.addView(vkEdit);

        CheckBox zinkCheck = new CheckBox(this);
        zinkCheck.setText("Enable Zink (OpenGL/GLES via Vulkan + Kopper)");
        zinkCheck.setChecked(Distro.isZinkEnabled(this));
        box.addView(zinkCheck);

        TextView gHint = new TextView(this);
        gHint.setText("Host GPU: " + WaylandServer.gpuStatusLabel()
            + "\nPlace guest Turnip + freedreno_icd.aarch64.json in /opt/turnip/ (see README).");
        gHint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        box.addView(gHint);

        ScrollView sv = new ScrollView(this);
        sv.addView(box);

        AlertDialog.Builder dlg = new AlertDialog.Builder(this)
            .setTitle("Settings")
            .setView(sv)
            .setPositiveButton("Save", (d0, w) -> {
                String chosen = mirrorKeys[Math.max(0, mSpin.getSelectedItemPosition())];
                Distro.saveConfig(this, chosen, pEdit.getText().toString(),
                    bEdit.getText().toString(), vkEdit.getText().toString(), zinkCheck.isChecked());
                customTarUrl = uEdit.getText().toString().trim();
                Distro d = selectedDistro();
                if (d != null && d.isInstalled(this)) {
                    Distro.syncRuntimeConfig(this, d.id, d.rootfsDir(this));
                }
                refreshControls();
            })
            .setNegativeButton("Cancel", null);
        if (Build.VERSION.SDK_INT >= 30 && !Environment.isExternalStorageManager()) {
            dlg.setNeutralButton("Storage Access", (d0, w) -> {
                try {
                    startActivity(new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        Uri.parse("package:" + getPackageName())));
                } catch (Throwable ignored) {}
            });
        }
        dlg.show();
    }

    private void showHelpDialog() {
        String msg = "Device ABI: " + Distro.deviceAbi() + "\n"
            + "Android API: " + Build.VERSION.SDK_INT + "\n"
            + "Host GPU: " + WaylandServer.gpuStatusLabel() + "\n\n"
            + "If heavy builds or pacman get killed on Android 12+, open Developer Options "
            + "and enable \"Disable child process restrictions\".";
        AlertDialog.Builder b = new AlertDialog.Builder(this)
            .setTitle("ArchDroid Info")
            .setMessage(msg)
            .setPositiveButton("OK", null);
        if (Build.VERSION.SDK_INT >= 31) {
            b.setNeutralButton("Developer Options", (d, w) -> {
                try { startActivity(new Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)); }
                catch (Throwable ignored) {}
            });
        }
        b.show();
    }

    @Override
    public void onSessionState(boolean running, String distroId, String termUrl, String error) {
        runOnUiThread(() -> {
            refreshControls();
            if (error != null) {
                statusText.setText("Start error: " + error);
            } else if (running && termUrl != null) {
                webView.loadUrl(termUrl);
            } else {
                webView.loadUrl("about:blank");
            }
        });
    }

    private HorizontalScrollView buildExtraKeysBar() {
        HorizontalScrollView hsv = new HorizontalScrollView(this);
        hsv.setBackgroundColor(Color.parseColor("#161b22"));
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(dp(4), dp(4), dp(4), dp(4));

        String[][] keys = {
            {"ESC", "\\x1b"}, {"TAB", "\\t"}, {"CTRL", "CTRL"},
            {"C-c", "\\x03"}, {"C-d", "\\x04"}, {"C-l", "\\x0c"},
            {"UP", "\\x1b[A"}, {"DN", "\\x1b[B"}, {"LT", "\\x1b[D"}, {"RT", "\\x1b[C"},
            {"|", "|"}, {"/", "/"}, {"-", "-"}, {"~", "~"}
        };
        for (String[] k : keys) {
            Button b = makeButton(k[0], "#21262d");
            b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            b.setPadding(dp(10), dp(4), dp(10), dp(4));
            if ("CTRL".equals(k[1])) {
                ctrlBtn = b;
                b.setOnClickListener(v -> {
                    ctrlSticky = !ctrlSticky;
                    ctrlBtn.setBackgroundColor(Color.parseColor(ctrlSticky ? "#1f6feb" : "#21262d"));
                    webView.evaluateJavascript("window.setCtrlSticky(" + ctrlSticky + ")", null);
                });
            } else {
                final String seq = k[1];
                b.setOnClickListener(v -> sendKeyToTerm(seq));
            }
            row.addView(b, marginParams(dp(3), 0, dp(3), 0));
        }
        hsv.addView(row);
        return hsv;
    }

    private void sendKeyToTerm(String jsEscaped) {
        if (ctrlSticky && jsEscaped.length() == 1) {
            char c = Character.toUpperCase(jsEscaped.charAt(0));
            if (c >= '@' && c <= '_') {
                jsEscaped = String.format("\\x%02x", (int) (c - '@'));
            }
            ctrlSticky = false;
            if (ctrlBtn != null) ctrlBtn.setBackgroundColor(Color.parseColor("#21262d"));
        }
        webView.evaluateJavascript("window.sendKey('" + jsEscaped + "')", null);
    }

    private Button makeButton(String label, String hexBg) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextColor(Color.WHITE);
        b.setBackgroundColor(Color.parseColor(hexBg));
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setMinHeight(dp(34));
        b.setMinimumHeight(dp(34));
        b.setPadding(dp(10), dp(4), dp(10), dp(4));
        return b;
    }

    private LinearLayout.LayoutParams marginParams(int l, int t, int r, int b) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(l, t, r, b);
        return lp;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
