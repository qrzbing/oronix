package today.honkai.oronix;

import android.app.Activity;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

public final class LogActivity extends Activity {
    static final String EXTRA_INSTANCE_ID = "instance_id";
    static final String EXTRA_CATEGORY = "category";
    private static final int REQ_EXPORT = 401;

    private UiKit.Palette p;
    private int i18nVer;
    private String instanceId;
    private String instanceName;
    private int activeCat = AppLogStore.CAT_APP;
    private final TextView[] tabViews = new TextView[3];
    private TextView logView;
    private TextView hintView;
    private final Runnable logListener = () -> runOnUiThread(() -> {
        if (activeCat != AppLogStore.CAT_WAYLAND) refreshLogs();
    });

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        i18nVer = I18n.version();
        p = UiKit.applyThemeAndBars(this);
        instanceId = getIntent() != null ? getIntent().getStringExtra(EXTRA_INSTANCE_ID) : "";
        activeCat = getIntent() != null ? getIntent().getIntExtra(EXTRA_CATEGORY, AppLogStore.CAT_APP) : AppLogStore.CAT_APP;
        Instance inst = InstanceStore.find(this, instanceId);
        instanceName = inst != null ? inst.name : I18n.t(S.log_all_instances);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(p.bg);

        LinearLayout topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setPadding(UiKit.dp(this, 10), UiKit.dp(this, 8), UiKit.dp(this, 10), UiKit.dp(this, 4));
        ImageView back = UiKit.iconButton(this, p, R.drawable.ic_back, p.textPrimary, I18n.t(S.common_back));
        back.setOnClickListener(v -> finish());
        topBar.addView(back);
        topBar.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1f));
        ImageView refresh = UiKit.iconButton(this, p, R.drawable.ic_refresh, p.textPrimary, I18n.t(S.common_refresh));
        refresh.setOnClickListener(v -> refreshLogs());
        topBar.addView(refresh);
        ImageView export = UiKit.iconButton(this, p, R.drawable.ic_download, p.textPrimary, I18n.t(S.common_export));
        export.setOnClickListener(v -> exportLogs());
        topBar.addView(export, UiKit.lpWrap(this, 4, 0, 0, 0));
        root.addView(topBar, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        LinearLayout col = UiKit.centeredColumn(this, true);

        TextView title = UiKit.text(this, I18n.t(S.log_title), 28f, p.textPrimary, UiKit.SANS_BOLD);
        title.setPadding(UiKit.dp(this, 2), UiKit.dp(this, 8), 0, UiKit.dp(this, 2));
        col.addView(title);

        TextView sub = UiKit.text(this, instanceName, 14f, p.textSecondary, UiKit.SANS);
        sub.setPadding(UiKit.dp(this, 2), 0, 0, UiKit.dp(this, 16));
        col.addView(sub);

        LinearLayout tabs = new LinearLayout(this);
        tabs.setOrientation(LinearLayout.HORIZONTAL);
        String[] labels = { I18n.t(S.log_tab_app), "Wayland", I18n.t(S.log_tab_event) };
        for (int i = 0; i < 3; i++) {
            int idx = i;
            TextView tv = UiKit.text(this, labels[i], 14.5f, p.textSecondary, UiKit.SANS_MED);
            tv.setGravity(Gravity.CENTER);
            tv.setMinimumHeight(UiKit.dp(this, 44));
            tv.setClickable(true);
            tv.setFocusable(true);
            tv.setOnClickListener(v -> selectTab(idx));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            if (i > 0) lp.setMarginStart(UiKit.dp(this, 10));
            tabs.addView(tv, lp);
            tabViews[i] = tv;
        }
        col.addView(tabs, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        hintView = UiKit.text(this, I18n.t(S.log_hint_newest), 12.5f, p.textTertiary, UiKit.SANS);
        hintView.setPadding(UiKit.dp(this, 2), UiKit.dp(this, 16), 0, UiKit.dp(this, 10));
        col.addView(hintView);

        logView = UiKit.text(this, "", 12f, p.textPrimary, Typeface.MONOSPACE);
        logView.setTextIsSelectable(true);
        logView.setLineSpacing(UiKit.dp(this, 3), 1f);
        logView.setPadding(UiKit.dp(this, 2), 0, UiKit.dp(this, 2), UiKit.dp(this, 16));
        col.addView(logView, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        scroll.addView(col);
        root.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        setContentView(root);

        UiKit.applySystemBarInsets(root, (l, t, r, b) -> {
            topBar.setPadding(UiKit.dp(this, 10) + l, t + UiKit.dp(this, 6), UiKit.dp(this, 10) + r, UiKit.dp(this, 4));
            scroll.setPadding(l, 0, r, b);
        });

        selectTab(activeCat);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (UiKit.isDark(this) != p.dark || I18n.version() != i18nVer) {
            recreate();
            return;
        }
        AppLogStore.addListener(logListener);
        refreshLogs();
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (UiKit.isDark(this) != p.dark || I18n.version() != i18nVer) recreate();
    }

    @Override
    protected void onPause() {
        AppLogStore.removeListener(logListener);
        super.onPause();
    }

    private void selectTab(int idx) {
        activeCat = idx;
        for (int i = 0; i < 3; i++) {
            boolean sel = i == idx;
            tabViews[i].setTextColor(sel ? p.textPrimary : p.textSecondary);
            tabViews[i].setTypeface(sel ? UiKit.SANS_BOLD : UiKit.SANS_MED);
            tabViews[i].setBackground(sel
                ? UiKit.roundRect(this, p.surface, 15f)
                : UiKit.roundRectStroke(this, p.bg, p.stroke, 1f, 15f));
        }
        hintView.setText(I18n.t(idx == AppLogStore.CAT_WAYLAND ? S.log_hint_wayland : S.log_hint_session));
        refreshLogs();
    }

    private void refreshLogs() {
        int cat = activeCat;
        if (cat == AppLogStore.CAT_WAYLAND) {
            new Thread(() -> {
                String txt = AppLogStore.format(instanceId, cat, true);
                runOnUiThread(() -> {
                    if (activeCat == cat) showLogText(txt);
                });
            }, "LogcatRead").start();
        } else {
            showLogText(AppLogStore.format(instanceId, cat, true));
        }
    }

    private void showLogText(String txt) {
        if (txt == null || txt.isEmpty()) {
            logView.setText(I18n.t(S.log_empty));
            logView.setTextColor(p.textTertiary);
        } else {
            logView.setText(txt);
            logView.setTextColor(p.textPrimary);
        }
    }

    @SuppressWarnings("deprecation")
    private void exportLogs() {
        Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("text/plain");
        String tag = activeCat == 0 ? "app" : (activeCat == 1 ? "wayland" : "event");
        i.putExtra(Intent.EXTRA_TITLE, "oronix-" + (instanceId.isEmpty() ? "all" : instanceId) + "-" + tag + ".log");
        try {
            startActivityForResult(i, REQ_EXPORT);
        } catch (Throwable t) {
            Toast.makeText(this, I18n.t(S.log_err_picker), Toast.LENGTH_SHORT).show();
        }
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == REQ_EXPORT && res == RESULT_OK && data != null && data.getData() != null) {
            Uri uri = data.getData();
            String content = AppLogStore.format(instanceId, activeCat, false);
            try (OutputStream os = getContentResolver().openOutputStream(uri)) {
                if (os != null) os.write(content.getBytes(StandardCharsets.UTF_8));
                Toast.makeText(this, I18n.t(S.log_exported), Toast.LENGTH_SHORT).show();
            } catch (Throwable t) {
                Toast.makeText(this, I18n.t(S.log_err_export, t.getMessage()), Toast.LENGTH_SHORT).show();
            }
        }
    }
}
