package today.honkai.oronix.ui;

import android.content.Intent;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Bundle;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import today.honkai.oronix.I18n;
import today.honkai.oronix.R;
import today.honkai.oronix.S;
import today.honkai.oronix.core.AppLogStore;
import today.honkai.oronix.distro.Instance;
import today.honkai.oronix.distro.InstanceStore;

public final class LogActivity extends OronixActivity {
    public static final String EXTRA_INSTANCE_ID = "instance_id";
    public static final String EXTRA_CATEGORY = "category";
    private static final int REQ_EXPORT = 401;

    private String instanceId;
    private String instanceName;
    private int activeCat = AppLogStore.CAT_APP;
    private final TextView[] tabViews = new TextView[3];
    private TextView logView;
    private TextView hintView;
    private final Runnable logListener = () -> runOnUiThread(() -> {
        if (isAlive() && activeCat != AppLogStore.CAT_WAYLAND) refreshLogs();
    });

    @Override
    protected boolean tracksWaylandForeground() {
        return false;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        String rawId = getIntent() != null ? getIntent().getStringExtra(EXTRA_INSTANCE_ID) : "";
        instanceId = rawId != null ? rawId : "";
        activeCat = getIntent() != null ? getIntent().getIntExtra(EXTRA_CATEGORY, AppLogStore.CAT_APP) : AppLogStore.CAT_APP;
        Instance inst = InstanceStore.find(this, instanceId);
        instanceName = inst != null ? inst.name : I18n.t(S.log_all_instances);

        initSubPage(I18n.t(S.log_title), instanceName, true);
        page.scroll.setFillViewport(true);

        ImageView refresh = UiKit.iconButton(this, p, R.drawable.ic_refresh, p.textPrimary, I18n.t(S.common_refresh));
        refresh.setOnClickListener(v -> refreshLogs());
        page.rightActions.addView(refresh);
        ImageView export = UiKit.iconButton(this, p, R.drawable.ic_download, p.textPrimary, I18n.t(S.common_export));
        export.setOnClickListener(v -> exportLogs());
        page.rightActions.addView(export, UiKit.lpWrap(this, 4, 0, 0, 0));

        LinearLayout tabs = new LinearLayout(this);
        tabs.setOrientation(LinearLayout.HORIZONTAL);
        String[] labels = { I18n.t(S.log_tab_app), "Wayland", I18n.t(S.log_tab_event) };
        for (int i = 0; i < 3; i++) {
            int idx = i;
            TextView tv = UiKit.text(this, labels[i], 14.5f, p.textSecondary, UiKit.SANS_MED);
            tv.setGravity(Gravity.CENTER);
            tv.setMinimumHeight(dp(44));
            tv.setClickable(true);
            tv.setFocusable(true);
            tv.setOnClickListener(v -> selectTab(idx));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            if (i > 0) lp.setMarginStart(dp(10));
            tabs.addView(tv, lp);
            tabViews[i] = tv;
        }
        page.col.addView(tabs, UiKit.lpMatchWrap(this, 4, 0));

        hintView = UiKit.text(this, I18n.t(S.log_hint_newest), 12.5f, p.textTertiary, UiKit.SANS);
        hintView.setPadding(dp(2), dp(16), 0, dp(10));
        page.col.addView(hintView);

        logView = UiKit.text(this, "", 12f, p.textPrimary, Typeface.MONOSPACE);
        logView.setTextIsSelectable(true);
        logView.setLineSpacing(dp(3), 1f);
        logView.setPadding(dp(2), 0, dp(2), dp(16));
        page.col.addView(logView, UiKit.lpMatchWrap(this, 0, 0));

        selectTab(activeCat);
    }

    @Override
    protected void onOronixResume() {
        AppLogStore.addListener(logListener);
        refreshLogs();
    }

    @Override
    protected void onOronixPause() {
        AppLogStore.removeListener(logListener);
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
            AsyncActionRunner.runAsync(this,
                () -> AppLogStore.format(instanceId, cat, true),
                txt -> { if (activeCat == cat) showLogText(txt); },
                null);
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
