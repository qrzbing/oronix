package today.honkai.oronix;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.res.Configuration;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/** Dedicated page for managing Nix store package sources and linking global extra binary caches. */
public final class SourcesActivity extends Activity {
    private final Handler main = new Handler(Looper.getMainLooper());
    private final AtomicInteger loadGen = new AtomicInteger();

    private UiKit.Palette p;
    private LinearLayout col;
    private Map<String, NixStoreLogic.SourceState> states = new HashMap<>();
    private Map<String, Integer> counts = new HashMap<>();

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
        ImageView add = UiKit.iconButton(this, p, R.drawable.ic_add, p.textPrimary, "添加自定义软件源");
        add.setOnClickListener(v -> showSourceDialog(null));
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
    protected void onResume() {
        super.onResume();
        if (UiKit.isDark(this) != p.dark) {
            recreate();
            return;
        }
        render();
        reloadStatusesAsync();
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (UiKit.isDark(this) != p.dark) recreate();
    }

    private void reloadStatusesAsync() {
        int gen = loadGen.incrementAndGet();
        Context app = getApplicationContext();
        Thread t = new Thread(() -> {
            List<NixStoreLogic.SourceSpec> all = NixStoreRepo.allSources(app);
            Map<String, NixStoreLogic.SourceState> nextStates = new HashMap<>();
            Map<String, Integer> nextCounts = new HashMap<>();
            for (NixStoreLogic.SourceSpec s : all) {
                NixStoreLogic.SourceState st = NixStoreRepo.loadSource(app, s.id);
                nextStates.put(s.id, st);
                nextCounts.put(s.id, NixStoreRepo.countIndexedPackages(app, st));
            }
            main.post(() -> {
                if (isFinishing() || isDestroyed() || gen != loadGen.get()) return;
                states = nextStates;
                counts = nextCounts;
                render();
            });
        }, "LoadSources");
        t.setDaemon(true);
        t.start();
    }

    private void render() {
        col.removeAllViews();
        List<NixStoreLogic.SourceSpec> custom = Distro.getCustomSources(this);
        List<MirrorLogic.ExtraCacheSpec> extras = Distro.getExtraCaches(this);

        TextView title = UiKit.text(this, "软件源", 28f, p.textPrimary, UiKit.SANS_BOLD);
        title.setPadding(dp(2), dp(8), 0, dp(2));
        col.addView(title);

        TextView sub = UiKit.text(this, "用于软件包商店的索引与安装源（所有实例共享）", 13.5f, p.textSecondary, UiKit.SANS);
        sub.setPadding(dp(2), 0, 0, dp(8));
        col.addView(sub);

        /* Built-in sources */
        col.addView(UiKit.sectionHeader(this, p, "内置软件源"));
        LinearLayout builtCard = MirrorsActivity.groupedCard(this, p);
        List<NixStoreLogic.SourceSpec> builtins = NixStoreLogic.builtinSources();
        for (int i = 0; i < builtins.size(); i++) {
            if (i > 0) builtCard.addView(UiKit.hairline(this, p, 18));
            NixStoreLogic.SourceSpec b = builtins.get(i);
            String bSub;
            if (b.isChannel()) {
                bSub = "官方频道 · " + formatStatus(b.id) + "\n经由「镜像源」下载索引与缓存";
            } else {
                StringBuilder sb = new StringBuilder();
                sb.append(b.flakeUrl).append('\n').append("内置 Flake · ").append(formatStatus(b.id));
                MirrorLogic.ExtraCacheSpec cache = MirrorLogic.findExtraCacheById(extras, b.cacheId);
                if (cache != null) {
                    sb.append("\n缓存：").append(cache.displayName());
                    if (!cache.enabled) sb.append("（已停用）");
                }
                bSub = sb.toString();
            }
            builtCard.addView(UiKit.settingsRow(this, p, b.name, bSub,
                UiKit.chevron(this, p), v -> showBuiltinInfo(b)));
        }
        col.addView(builtCard, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        /* Custom Flake sources */
        col.addView(UiKit.sectionHeader(this, p, "自定义软件源"));
        LinearLayout custCard = MirrorsActivity.groupedCard(this, p);
        if (custom.isEmpty()) {
            custCard.addView(UiKit.settingsRow(this, p, "添加自定义 Flake 源",
                "支持 github:/gitlab:/git+https:/https:/path:（含各类 NUR 仓库）",
                UiKit.chevron(this, p), v -> showSourceDialog(null)));
        } else {
            for (int i = 0; i < custom.size(); i++) {
                if (i > 0) custCard.addView(UiKit.hairline(this, p, 18));
                custCard.addView(buildCustomRow(custom.get(i), extras));
            }
            custCard.addView(UiKit.hairline(this, p, 18));
            custCard.addView(UiKit.settingsRow(this, p, "添加自定义 Flake 源", null,
                UiKit.chevron(this, p), v -> showSourceDialog(null)));
        }
        col.addView(custCard, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        /* Related mirror & binary caches link */
        col.addView(UiKit.sectionHeader(this, p, "镜像源与二进制缓存"));
        LinearLayout linkCard = MirrorsActivity.groupedCard(this, p);
        int enabledCaches = 0;
        for (MirrorLogic.ExtraCacheSpec c : extras) if (c.enabled && !c.url.isEmpty()) enabledCaches++;
        String cacheSub = "当前镜像：" + Distro.activeMirror(this).name
            + (extras.isEmpty() ? " · 暂无额外二进制缓存"
                : (" · 已启用 " + enabledCaches + " / " + extras.size() + " 个额外缓存"));
        linkCard.addView(UiKit.settingsRow(this, p, "管理全部镜像源与二进制缓存", cacheSub,
            UiKit.chevron(this, p), v -> startActivity(new Intent(this, MirrorsActivity.class))));
        col.addView(linkCard, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView note = UiKit.text(this,
            "刷新或拉取软件源索引请在具体实例的「软件包商店」内执行（会使用该实例的代理与镜像设置）。"
                + "\n在软件源中关联或新建的二进制缓存会写入「镜像源 → 额外二进制缓存」全局列表，并同步到非手动维护实例的 /etc/nix/nix.conf；手动维护（manual）实例或关闭自动同步时不会自动修改，请在实例配置编辑器中更新 nix.conf / nix.local.conf。",
            12f, p.textTertiary, UiKit.SANS);
        note.setPadding(dp(4), dp(12), dp(4), dp(8));
        col.addView(note);
    }

    private View buildCustomRow(NixStoreLogic.SourceSpec spec, List<MirrorLogic.ExtraCacheSpec> extras) {
        ImageView dots = UiKit.iconButton(this, p, R.drawable.ic_dots, p.textTertiary, "操作");
        dots.setLayoutParams(new LinearLayout.LayoutParams(dp(34), dp(34)));
        dots.setPadding(dp(7), dp(7), dp(7), dp(7));
        dots.setOnClickListener(v -> showSourceMenu(v, spec));

        StringBuilder sub = new StringBuilder();
        sub.append(spec.flakeUrl).append('\n').append(formatStatus(spec.id));
        MirrorLogic.ExtraCacheSpec cache = MirrorLogic.findExtraCacheById(extras, spec.cacheId);
        if (cache != null) {
            sub.append("\n缓存：").append(cache.displayName());
            if (!cache.enabled) sub.append("（已停用）");
        }
        return UiKit.settingsRow(this, p, spec.name, sub.toString(), dots, v -> showSourceDialog(spec));
    }

    private String formatStatus(String sourceId) {
        NixStoreLogic.SourceState st = states.get(sourceId);
        if (st == null) st = NixStoreLogic.SourceState.defaultFor(sourceId);
        Integer cnt = counts.get(sourceId);
        String countPart = cnt == null ? "读取中..."
            : (cnt >= 0 ? String.format(Locale.US, "%,d 包", cnt) : "未拉取索引");
        return st.shortRev() + " · " + countPart;
    }

    private void showBuiltinInfo(NixStoreLogic.SourceSpec spec) {
        NixStoreLogic.SourceState st = states.get(spec.id);
        if (st == null) st = NixStoreRepo.loadSource(this, spec.id);
        Integer cnt = counts.get(spec.id);
        String countStr = (cnt != null && cnt >= 0) ? String.format(Locale.US, "%,d 个软件包", cnt) : "未拉取索引";
        String msg;
        if (spec.isChannel()) {
            msg = "类型：内置官方频道（不可删除）\n"
                + "锁定版本：" + (st.rev.isEmpty() ? "未锁定" : st.rev) + "\n"
                + "本地索引：" + countStr + "\n"
                + "当前镜像：" + Distro.activeMirror(this).name + "\n\n"
                + "如需刷新或推进锁定版本，请打开任意实例的「软件包商店」点击右上角刷新按钮。";
        } else {
            MirrorLogic.ExtraCacheSpec cache = MirrorLogic.findExtraCacheById(Distro.getExtraCaches(this), spec.cacheId);
            String cacheStr = cache == null ? "无"
                : (cache.displayName() + (cache.enabled ? "（已启用）" : "（已停用）") + " · " + cache.url);
            msg = "类型：内置 Flake 源（不可删除）\n"
                + "Flake 地址：" + spec.flakeUrl + "\n"
                + "锁定版本：" + (st.rev.isEmpty() ? "未锁定" : st.rev) + "\n"
                + "本地索引：" + countStr + "\n"
                + "关联缓存：" + cacheStr + "\n\n"
                + "如需拉取或刷新索引，请打开任意实例的「软件包商店」切换至此源并点击刷新。";
        }
        AlertDialog.Builder b = new AlertDialog.Builder(this)
            .setTitle(spec.name)
            .setMessage(msg)
            .setPositiveButton("确定", null);
        if (spec.isFlake() && !spec.cacheId.isEmpty()) {
            b.setNeutralButton("管理二进制缓存", (d, w) -> startActivity(new Intent(this, MirrorsActivity.class)));
        }
        b.show();
    }

    private void showSourceMenu(View anchor, NixStoreLogic.SourceSpec spec) {
        PopupMenu pm = new PopupMenu(this, anchor);
        pm.getMenu().add(0, 1, 0, "编辑");
        pm.getMenu().add(0, 2, 1, "删除");
        pm.setOnMenuItemClickListener(item -> {
            if (item.getItemId() == 1) showSourceDialog(spec);
            else if (item.getItemId() == 2) confirmDeleteSource(spec);
            return true;
        });
        pm.show();
    }

    private void showSourceDialog(NixStoreLogic.SourceSpec editing) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(12), dp(20), dp(4));

        EditText nameEt = MirrorsActivity.addField(this, p, box, "名称", "例如：我的 NUR 或本地 Flake",
            editing != null ? editing.name : "", false);
        EditText flakeEt = MirrorsActivity.addField(this, p, box, "Flake 地址", "github:owner/repo 或 path:/root/oronix-nix",
            editing != null ? editing.flakeUrl : "", true);

        /* Optional linked global binary cache */
        final String[] selectedCacheId = { "" };
        if (editing != null && MirrorLogic.findExtraCacheById(Distro.getExtraCaches(this), editing.cacheId) != null) {
            selectedCacheId[0] = editing.cacheId;
        }
        final boolean[] cacheTouched = { false };

        LinearLayout cacheHeader = new LinearLayout(this);
        cacheHeader.setOrientation(LinearLayout.HORIZONTAL);
        cacheHeader.setGravity(Gravity.CENTER_VERTICAL);
        cacheHeader.setPadding(0, dp(14), 0, dp(4));
        TextView cacheLabel = UiKit.text(this, "二进制缓存（可选）", 12f, p.textSecondary, UiKit.SANS_MED);
        cacheHeader.addView(cacheLabel, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView editCacheBtn = UiKit.text(this, "编辑此缓存", 12f, p.accentText, UiKit.SANS_MED);
        editCacheBtn.setPadding(dp(8), dp(2), dp(2), dp(2));
        editCacheBtn.setClickable(true);
        cacheHeader.addView(editCacheBtn);
        box.addView(cacheHeader);

        LinearLayout cacheBox = new LinearLayout(this);
        cacheBox.setOrientation(LinearLayout.HORIZONTAL);
        cacheBox.setGravity(Gravity.CENTER_VERTICAL);
        cacheBox.setBackground(UiKit.rippleRound(this, p.surfaceMuted, p.surfacePressed, 12f));
        cacheBox.setPadding(dp(12), dp(10), dp(8), dp(10));
        cacheBox.setClickable(true);
        TextView cacheText = UiKit.text(this, "", 13f, p.textPrimary, UiKit.SANS);
        cacheBox.addView(cacheText, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        cacheBox.addView(UiKit.chevron(this, p), UiKit.lpWrap(this, 6, 0, 0, 0));
        box.addView(cacheBox, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        Runnable updateCacheBox = () -> {
            MirrorLogic.ExtraCacheSpec c = MirrorLogic.findExtraCacheById(Distro.getExtraCaches(this), selectedCacheId[0]);
            if (c == null) {
                selectedCacheId[0] = "";
                cacheText.setTextColor(p.textSecondary);
                cacheText.setText("未关联（点击选择已有缓存或新建）");
                editCacheBtn.setVisibility(View.GONE);
            } else {
                cacheText.setTextColor(p.textPrimary);
                cacheText.setText(c.displayName() + (c.enabled ? "" : "（已停用）") + "\n" + c.effectiveUrl());
                editCacheBtn.setVisibility(c.builtin ? View.GONE : View.VISIBLE);
            }
        };
        updateCacheBox.run();

        cacheBox.setOnClickListener(v -> {
            List<MirrorLogic.ExtraCacheSpec> extras = Distro.getExtraCaches(this);
            String[] labels = new String[extras.size() + 2];
            labels[0] = (selectedCacheId[0].isEmpty() ? "✓ " : "") + "不关联";
            for (int i = 0; i < extras.size(); i++) {
                MirrorLogic.ExtraCacheSpec c = extras.get(i);
                labels[i + 1] = (c.id.equals(selectedCacheId[0]) ? "✓ " : "")
                    + c.displayName() + " · " + c.url + (c.enabled ? "" : "（已停用）");
            }
            labels[extras.size() + 1] = "+ 新建额外二进制缓存...";
            new AlertDialog.Builder(this)
                .setTitle("选择二进制缓存")
                .setItems(labels, (d, which) -> {
                    if (which == 0) {
                        selectedCacheId[0] = "";
                        updateCacheBox.run();
                    } else if (which <= extras.size()) {
                        selectedCacheId[0] = extras.get(which - 1).id;
                        updateCacheBox.run();
                    } else {
                        MirrorsActivity.showExtraCacheDialog(this, p, null,
                            "保存后将加入全局额外二进制缓存列表，并同步到非手动实例的 nix.conf。",
                            created -> {
                                selectedCacheId[0] = created.id;
                                cacheTouched[0] = true;
                                updateCacheBox.run();
                            });
                    }
                })
                .show();
        });

        editCacheBtn.setOnClickListener(v -> {
            MirrorLogic.ExtraCacheSpec cur = MirrorLogic.findExtraCacheById(Distro.getExtraCaches(this), selectedCacheId[0]);
            if (cur == null || cur.builtin) return;
            MirrorsActivity.showExtraCacheDialog(this, p, cur,
                "修改将同步影响所有使用该缓存的软件源与非手动实例的 nix.conf。",
                updated -> {
                    cacheTouched[0] = true;
                    updateCacheBox.run();
                });
        });

        /* Collapsible advanced options */
        boolean hasAdv = editing != null && (!editing.indexUrl.isEmpty() || !editing.attrStripPrefix.isEmpty());
        final boolean[] advOpen = { hasAdv };
        TextView advToggle = UiKit.text(this, "", 12.5f, p.accentText, UiKit.SANS_MED);
        advToggle.setPadding(0, dp(16), 0, dp(4));
        advToggle.setClickable(true);
        box.addView(advToggle);

        LinearLayout advBox = new LinearLayout(this);
        advBox.setOrientation(LinearLayout.VERTICAL);
        EditText idxEt = MirrorsActivity.addField(this, p, advBox,
            "索引 JSON 地址（可选，留空用 nix search 扫描）",
            "https://.../packages.json 或 .json.br",
            editing != null ? editing.indexUrl : "", true);
        EditText stripEt = MirrorsActivity.addField(this, p, advBox,
            "属性前缀剥离（可选，例如 nur.）",
            "留空不剥离",
            editing != null ? editing.attrStripPrefix : "", false);
        box.addView(advBox);

        Runnable syncAdv = () -> {
            advToggle.setText((advOpen[0] ? "▾ " : "▸ ") + "高级选项（预构建索引 / 前缀剥离）");
            advBox.setVisibility(advOpen[0] ? View.VISIBLE : View.GONE);
        };
        syncAdv.run();
        advToggle.setOnClickListener(v -> {
            advOpen[0] = !advOpen[0];
            syncAdv.run();
        });

        ScrollView sv = new ScrollView(this);
        sv.addView(box);
        AlertDialog dlg = new AlertDialog.Builder(this)
            .setTitle(editing != null ? "编辑软件源" : "添加自定义 Flake 源")
            .setView(sv)
            .setPositiveButton("保存", null)
            .setNegativeButton("取消", null)
            .create();
        dlg.setOnDismissListener(d -> {
            if (cacheTouched[0]) render();
        });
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
            String cacheId = selectedCacheId[0];
            if (!cacheId.isEmpty() && MirrorLogic.findExtraCacheById(Distro.getExtraCaches(this), cacheId) == null) {
                cacheId = "";
            }
            List<NixStoreLogic.SourceSpec> list = Distro.getCustomSources(this);
            String id = editing != null ? editing.id : uniqueSourceId(list, name);
            NixStoreLogic.SourceSpec spec = new NixStoreLogic.SourceSpec(
                id, name, NixStoreLogic.SOURCE_TYPE_FLAKE, flakeUrl, idxUrl, strip, cacheId, false);
            boolean indexChanged = editing != null && editing.indexConfigChanged(spec);
            if (editing != null) {
                for (int i = 0; i < list.size(); i++) {
                    if (list.get(i).id.equals(editing.id)) { list.set(i, spec); break; }
                }
            } else {
                list.add(spec);
            }
            Distro.saveCustomSources(this, list);
            if (indexChanged) {
                NixStoreRepo.deleteCustomSourceState(getApplicationContext(), spec.id);
                states.remove(spec.id);
                counts.remove(spec.id);
                Toast.makeText(this, "已保存，源地址已变更并清空旧索引，请在商店重新拉取", Toast.LENGTH_LONG).show();
            }
            cacheTouched[0] = false;
            dlg.dismiss();
            render();
            reloadStatusesAsync();
        }));
        dlg.show();
    }

    private void confirmDeleteSource(NixStoreLogic.SourceSpec spec) {
        List<NixStoreLogic.SourceSpec> all = NixStoreRepo.allSources(this);
        MirrorLogic.ExtraCacheSpec linked = MirrorLogic.findExtraCacheById(Distro.getExtraCaches(this), spec.cacheId);
        int others = linked != null ? NixStoreLogic.countSourcesUsingCache(all, linked.id, spec.id) : 0;

        String msg = "仅移除软件源配置与本地索引缓存，不会卸载已安装到实例 profile 中的软件包。";
        if (linked != null && linked.builtin) {
            msg += "\n\n关联的二进制缓存「" + linked.displayName() + "」为内置缓存，将予以保留（可在「镜像源」中停用）。";
        } else if (linked != null && others > 0) {
            msg += "\n\n关联的二进制缓存「" + linked.displayName() + "」仍被其他 " + others + " 个软件源引用，将予以保留。";
        }

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(22), dp(12), dp(22), dp(4));
        box.addView(UiKit.text(this, msg, 13.5f, p.textSecondary, UiKit.SANS));

        final CheckBox rmCacheCb;
        if (linked != null && !linked.builtin && others == 0) {
            rmCacheCb = new CheckBox(this);
            rmCacheCb.setText("同时移除关联的二进制缓存（" + linked.displayName() + "）");
            rmCacheCb.setChecked(false);
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            clp.topMargin = dp(12);
            box.addView(rmCacheCb, clp);
        } else {
            rmCacheCb = null;
        }

        new AlertDialog.Builder(this)
            .setTitle("删除软件源「" + spec.name + "」？")
            .setView(box)
            .setPositiveButton("删除", (d, w) -> {
                List<NixStoreLogic.SourceSpec> list = Distro.getCustomSources(this);
                list.removeIf(x -> x.id.equals(spec.id));
                Distro.saveCustomSources(this, list);
                NixStoreRepo.deleteCustomSourceState(getApplicationContext(), spec.id);
                states.remove(spec.id);
                counts.remove(spec.id);
                if (spec.id.equals(Distro.getLastStoreSource(this))) {
                    Distro.setLastStoreSource(this, NixStoreLogic.DEFAULT_SOURCE_ID);
                }
                if (rmCacheCb != null && rmCacheCb.isChecked() && linked != null) {
                    List<MirrorLogic.ExtraCacheSpec> extras = Distro.getExtraCaches(this);
                    extras.removeIf(c -> c.id.equals(linked.id));
                    Distro.saveExtraCaches(this, extras);
                    MirrorsActivity.syncCachesWithNotice(this, "已删除软件源及关联缓存");
                } else {
                    Toast.makeText(this, "已删除软件源 " + spec.name, Toast.LENGTH_SHORT).show();
                }
                render();
            })
            .setNegativeButton("取消", null)
            .show();
    }

    private static String uniqueSourceId(List<NixStoreLogic.SourceSpec> list, String name) {
        String base = NixStoreLogic.sanitizeSourceId(name);
        if (base.isEmpty() || NixStoreLogic.isBuiltinSourceId(base)) base = "src";
        String cand = base;
        int n = 2;
        while (true) {
            boolean used = NixStoreLogic.isBuiltinSourceId(cand);
            for (NixStoreLogic.SourceSpec s : list) if (s.id.equals(cand)) { used = true; break; }
            if (!used) return cand;
            cand = base + "-" + (n++);
        }
    }

    private int dp(float v) { return UiKit.dp(this, v); }
}
