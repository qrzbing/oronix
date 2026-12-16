package today.honkai.lgd;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.os.Bundle;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;
import java.util.List;
import java.util.Locale;

/** Dedicated page for choosing built-in mirrors, defining custom mirrors, and configuring HTTP headers. */
public final class MirrorsActivity extends Activity {
    private UiKit.Palette p;
    private LinearLayout col;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        p = UiKit.applyThemeAndBars(this);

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
        ImageView add = UiKit.iconButton(this, p, R.drawable.ic_add, p.textPrimary, "添加自定义镜像源");
        add.setOnClickListener(v -> showMirrorDialog(null));
        topBar.addView(add);
        root.addView(topBar, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        col = UiKit.centeredColumn(this, false);
        scroll.addView(col);
        root.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        setContentView(root);

        UiKit.applySystemBarInsets(root, (l, t, r, b) -> {
            topBar.setPadding(dp(10) + l, t + dp(6), dp(10) + r, dp(4));
            scroll.setPadding(l, 0, r, b + dp(12));
        });

        render();
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (UiKit.isDark(this) != p.dark) recreate();
    }

    private void render() {
        col.removeAllViews();
        MirrorLogic.MirrorSpec active = Distro.activeMirror(this);
        List<MirrorLogic.MirrorSpec> custom = Distro.getCustomMirrors(this);

        TextView title = UiKit.text(this, "镜像源", 28f, p.textPrimary, UiKit.SANS_BOLD);
        title.setPadding(dp(2), dp(8), 0, dp(2));
        col.addView(title);

        TextView sub = UiKit.text(this, "用于 Nix 二进制缓存与引导环境下载", 13.5f, p.textSecondary, UiKit.SANS);
        sub.setPadding(dp(2), 0, 0, dp(8));
        col.addView(sub);

        /* Built-in mirrors */
        col.addView(UiKit.sectionHeader(this, p, "内置镜像源"));
        LinearLayout builtCard = groupedCard();
        for (int i = 0; i < MirrorLogic.BUILTIN.size(); i++) {
            if (i > 0) builtCard.addView(UiKit.hairline(this, p, 18));
            builtCard.addView(buildMirrorRow(MirrorLogic.BUILTIN.get(i), active.id));
        }
        col.addView(builtCard, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        /* Custom mirrors */
        col.addView(UiKit.sectionHeader(this, p, "自定义镜像源"));
        LinearLayout custCard = groupedCard();
        if (custom.isEmpty()) {
            custCard.addView(UiKit.settingsRow(this, p, "添加自定义镜像源",
                "支持统一根地址或单独指定 Nix 二进制缓存地址",
                UiKit.chevron(this, p), v -> showMirrorDialog(null)));
        } else {
            for (int i = 0; i < custom.size(); i++) {
                if (i > 0) custCard.addView(UiKit.hairline(this, p, 18));
                custCard.addView(buildMirrorRow(custom.get(i), active.id));
            }
            custCard.addView(UiKit.hairline(this, p, 18));
            custCard.addView(UiKit.settingsRow(this, p, "添加自定义镜像源", null,
                UiKit.chevron(this, p), v -> showMirrorDialog(null)));
        }
        col.addView(custCard, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        /* Sync & HTTP headers */
        col.addView(UiKit.sectionHeader(this, p, "同步与请求头"));
        LinearLayout optCard = groupedCard();
        Switch syncSw = new Switch(this);
        syncSw.setChecked(Distro.isSyncMirrorsEnabled(this));
        syncSw.setOnCheckedChangeListener((b, on) -> {
            Distro.setSyncMirrorsEnabled(this, on);
            if (on) syncAllAsync();
        });
        optCard.addView(UiKit.settingsRow(this, p, "启动时同步镜像源到实例",
            "关闭后将保留你在容器内手动修改的 /etc/nix/nix.conf（额外配置建议写入 nix.local.conf）",
            syncSw, v -> syncSw.toggle()));
        optCard.addView(UiKit.hairline(this, p, 18));

        String customUa = Distro.getCustomUserAgent(this);
        String uaSub = customUa.isEmpty()
            ? ("浏览器默认：" + Distro.defaultBrowserUserAgent(this))
            : ("自定义：" + customUa);
        optCard.addView(UiKit.settingsRow(this, p, "User-Agent", uaSub,
            UiKit.chevron(this, p), v -> showUserAgentDialog()));
        col.addView(optCard, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView note = UiKit.text(this,
            "下载请求会附带浏览器 User-Agent、Accept 与 Accept-Language（"
                + MirrorLogic.buildAcceptLanguage(Locale.getDefault())
                + "）请求头；若「设置 → HTTP 代理」留空，将自动跟随系统网络代理。",
            12f, p.textTertiary, UiKit.SANS);
        note.setPadding(dp(4), dp(12), dp(4), dp(8));
        col.addView(note);
    }

    private View buildMirrorRow(MirrorLogic.MirrorSpec m, String activeId) {
        boolean sel = m.id.equals(activeId);
        LinearLayout trailing = new LinearLayout(this);
        trailing.setOrientation(LinearLayout.HORIZONTAL);
        trailing.setGravity(Gravity.CENTER_VERTICAL);
        if (sel) {
            ImageView chk = new ImageView(this);
            chk.setImageResource(R.drawable.ic_check);
            chk.setImageTintList(ColorStateList.valueOf(p.accent));
            trailing.addView(chk, new LinearLayout.LayoutParams(dp(20), dp(20)));
        }
        if (!m.builtin) {
            ImageView dots = UiKit.iconButton(this, p, R.drawable.ic_dots, p.textTertiary, "操作");
            dots.setLayoutParams(new LinearLayout.LayoutParams(dp(34), dp(34)));
            dots.setPadding(dp(7), dp(7), dp(7), dp(7));
            dots.setOnClickListener(v -> showCustomMenu(v, m));
            trailing.addView(dots, UiKit.lpWrap(this, 4, 0, 0, 0));
        }
        LinearLayout row = UiKit.settingsRow(this, p, m.name, MirrorLogic.subtitle(m), trailing, v -> selectMirror(m));
        if (sel) row.setBackground(UiKit.rippleRound(this, p.accentSoft, p.accentPressed, 0));
        return row;
    }

    private void selectMirror(MirrorLogic.MirrorSpec m) {
        Distro.setMirror(this, m.id);
        render();
        if (Distro.isSyncMirrorsEnabled(this)) {
            syncAllAsync();
            Toast.makeText(this, "已切换为 " + m.name + "（已同步到非手动实例的 nix.conf）", Toast.LENGTH_SHORT).show();
        } else {
            Toast.makeText(this, "已切换为 " + m.name + "（仅用于新下载）", Toast.LENGTH_SHORT).show();
        }
    }

    private void showCustomMenu(View anchor, MirrorLogic.MirrorSpec m) {
        PopupMenu pm = new PopupMenu(this, anchor);
        pm.getMenu().add(0, 1, 0, "编辑");
        pm.getMenu().add(0, 2, 1, "删除");
        pm.setOnMenuItemClickListener(item -> {
            if (item.getItemId() == 1) {
                showMirrorDialog(m);
            } else if (item.getItemId() == 2) {
                List<MirrorLogic.MirrorSpec> list = Distro.getCustomMirrors(this);
                list.removeIf(x -> x.id.equals(m.id));
                Distro.saveCustomMirrors(this, list);
                boolean instChanged = false;
                for (Instance inst : InstanceStore.list(this)) {
                    if (m.id.equals(inst.mirrorId)) { inst.mirrorId = null; instChanged = true; }
                }
                if (instChanged) InstanceStore.save(this);
                if (m.id.equals(Distro.getMirror(this))) {
                    Distro.setMirror(this, MirrorLogic.ID_TUNA);
                    if (Distro.isSyncMirrorsEnabled(this)) syncAllAsync();
                } else if (instChanged) {
                    syncAllAsync();
                }
                render();
            }
            return true;
        });
        pm.show();
    }

    private void showMirrorDialog(MirrorLogic.MirrorSpec editing) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(12), dp(20), dp(4));

        EditText nameEt = addField(box, "名称", "例如：公司内网镜像", editing != null ? editing.name : "", false);
        EditText baseEt = addField(box, "通用镜像根地址（可选）", "https://mirrors.example.com", editing != null ? editing.baseUrl : "", true);
        EditText nixEt = addField(box, "Nix 缓存地址覆盖（留空用根地址/nix-channels/store）", "https://.../nix-channels/store", editing != null ? editing.nix : "", true);

        ScrollView sv = new ScrollView(this);
        sv.addView(box);
        AlertDialog dlg = new AlertDialog.Builder(this)
            .setTitle(editing != null ? "编辑镜像源" : "添加自定义镜像源")
            .setView(sv)
            .setPositiveButton("保存", null)
            .setNegativeButton("取消", null)
            .create();
        dlg.setOnShowListener(d -> dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String name = nameEt.getText().toString().trim();
            if (name.isEmpty()) {
                Toast.makeText(this, "请输入镜像源名称", Toast.LENGTH_SHORT).show();
                return;
            }
            String[] raws = { baseEt.getText().toString(), nixEt.getText().toString() };
            String[] norms = new String[raws.length];
            for (int i = 0; i < raws.length; i++) {
                String t = raws[i].trim();
                if (t.isEmpty()) { norms[i] = ""; continue; }
                norms[i] = MirrorLogic.normalizeUrl(t);
                if (norms[i].isEmpty()) {
                    Toast.makeText(this, "地址无效（仅支持 http:// 或 https://，且不能含空格/引号/#）：" + t, Toast.LENGTH_LONG).show();
                    return;
                }
            }
            List<MirrorLogic.MirrorSpec> list = Distro.getCustomMirrors(this);
            String id = editing != null ? editing.id : uniqueCustomId(list, name);
            String alpine = editing != null ? editing.alpine : "";
            MirrorLogic.MirrorSpec spec = new MirrorLogic.MirrorSpec(id, name, norms[0], alpine, norms[1], false);
            if (!spec.hasAnyUrl()) {
                Toast.makeText(this, "请至少填写通用根地址或 Nix 缓存地址", Toast.LENGTH_SHORT).show();
                return;
            }
            if (editing != null) {
                for (int i = 0; i < list.size(); i++) {
                    if (list.get(i).id.equals(editing.id)) { list.set(i, spec); break; }
                }
            } else {
                list.add(spec);
            }
            Distro.saveCustomMirrors(this, list);
            if (editing == null || editing.id.equals(Distro.getMirror(this))) {
                Distro.setMirror(this, spec.id);
                if (Distro.isSyncMirrorsEnabled(this)) syncAllAsync();
            }
            dlg.dismiss();
            render();
        }));
        dlg.show();
    }

    private void showUserAgentDialog() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(12), dp(20), dp(4));
        EditText et = new EditText(this);
        et.setMinLines(2);
        et.setMaxLines(4);
        et.setHint("留空使用本机浏览器默认 User-Agent");
        et.setText(Distro.getCustomUserAgent(this));
        et.setTextSize(13f);
        box.addView(et);
        TextView def = UiKit.text(this, "当前默认：\n" + Distro.defaultBrowserUserAgent(this), 11.5f, p.textTertiary, UiKit.SANS);
        def.setPadding(0, dp(8), 0, 0);
        box.addView(def);
        new AlertDialog.Builder(this)
            .setTitle("自定义 User-Agent")
            .setView(box)
            .setPositiveButton("保存", (d, w) -> {
                Distro.setCustomUserAgent(this, et.getText().toString());
                render();
            })
            .setNeutralButton("恢复默认", (d, w) -> {
                Distro.setCustomUserAgent(this, "");
                render();
            })
            .setNegativeButton("取消", null)
            .show();
    }

    private EditText addField(LinearLayout box, String label, String hint, String value, boolean isUrl) {
        TextView tv = UiKit.text(this, label, 12f, p.textSecondary, UiKit.SANS_MED);
        tv.setPadding(0, dp(10), 0, dp(2));
        box.addView(tv);
        EditText et = new EditText(this);
        et.setSingleLine(true);
        et.setHint(hint);
        et.setText(value);
        et.setTextSize(13.5f);
        if (isUrl) et.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        box.addView(et);
        return et;
    }

    private static String uniqueCustomId(List<MirrorLogic.MirrorSpec> list, String name) {
        String base = "custom-" + InstanceStore.sanitizeId(name);
        if ("custom-".equals(base)) base = "custom-" + (System.currentTimeMillis() % 100000);
        String cand = base;
        int n = 2;
        while (MirrorLogic.isBuiltinId(cand) || containsId(list, cand)) {
            cand = base + "-" + (n++);
        }
        return cand;
    }

    private static boolean containsId(List<MirrorLogic.MirrorSpec> list, String id) {
        for (MirrorLogic.MirrorSpec m : list) if (m.id.equals(id)) return true;
        return false;
    }

    private void syncAllAsync() {
        Context app = getApplicationContext();
        Thread t = new Thread(() -> Distro.syncAllInstalled(app), "SyncMirrors");
        t.setDaemon(true);
        t.start();
    }

    private LinearLayout groupedCard() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(UiKit.roundRect(this, p.surface, 20f));
        UiKit.clipRounded(card, dp(20));
        return card;
    }

    private int dp(float v) { return UiKit.dp(this, v); }
}
