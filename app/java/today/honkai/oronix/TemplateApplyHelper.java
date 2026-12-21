package today.honkai.oronix;

import android.app.Activity;
import android.content.Context;
import android.graphics.Typeface;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Applies a declarative TemplateSpec to either a newly created instance or an existing instance:
 * 1. Explicit trust confirmation for any new/modified custom binary caches or Flake sources.
 * 2. Portable instance settings / appOverrides / customApps merge (incremental, never uninstalling packages).
 * 3. System filtering, dry-run preflight confirmation (with explicit unfree consent & --max-jobs 0 guard),
 *    sequential installation with progress, and post-install summary with one-tap retry for failures.
 */
final class TemplateApplyHelper {

    private static final int STATUS_READY = 0;
    private static final int STATUS_UNFREE = 1;
    private static final int STATUS_NEEDS_BUILD = 2;
    private static final int STATUS_ERROR = 3;

    private static final class PreflightItem {
        final TemplateLogic.TemplatePkg pkg;
        final NixStoreLogic.SourceSpec spec;
        final NixStoreLogic.SourceState src;
        final NixStoreLogic.DryRunPlan plan;
        final boolean requiresUnfreeConsent;
        final int status;
        final String note;

        PreflightItem(TemplateLogic.TemplatePkg pkg, NixStoreLogic.SourceSpec spec,
                      NixStoreLogic.SourceState src, NixStoreLogic.DryRunPlan plan,
                      boolean requiresUnfreeConsent, int status, String note) {
            this.pkg = pkg;
            this.spec = spec;
            this.src = src;
            this.plan = plan;
            this.requiresUnfreeConsent = requiresUnfreeConsent;
            this.status = status;
            this.note = note != null ? note : "";
        }
    }

    private static final class FailedInstall {
        final PreflightItem item;
        final String error;

        FailedInstall(PreflightItem item, String error) {
            this.item = item;
            this.error = error != null ? error : "未知错误";
        }
    }

    static void apply(Activity act, UiKit.Palette p, Instance inst,
                      TemplateLogic.TemplateSpec template, boolean isNewInstance,
                      Runnable onFinished) {
        applyWithResult(act, p, inst, template, isNewInstance,
            onFinished != null ? (applied -> onFinished.run()) : null);
    }

    static void applyWithResult(Activity act, UiKit.Palette p, Instance inst,
                                TemplateLogic.TemplateSpec template, boolean isNewInstance,
                                Consumer<Boolean> onFinished) {
        Consumer<Boolean> done = onFinished != null ? onFinished : applied -> {};
        if (act == null || act.isFinishing() || act.isDestroyed() || inst == null || template == null) {
            done.accept(false);
            return;
        }
        if (!template.hasAnythingToApply()) {
            if (!isNewInstance) {
                Toast.makeText(act, "该模板无额外软件或可应用配置", Toast.LENGTH_SHORT).show();
            }
            done.accept(false);
            return;
        }
        stepTrustSourcesAndCaches(act, p, inst, template, isNewInstance, done);
    }

    /* ======================== STEP 1: TRUST CONFIRMATION ======================== */

    private static List<String> collectExecutableOverrides(TemplateLogic.TemplateSpec template) {
        List<String> lines = new ArrayList<>();
        if (template == null) return lines;
        for (Map.Entry<String, TemplateLogic.TemplateAppOverride> e : template.appOverrides.entrySet()) {
            TemplateLogic.TemplateAppOverride ov = e.getValue();
            if (ov == null) continue;
            boolean hasArgs = ov.extraArgs != null && !ov.extraArgs.trim().isEmpty();
            boolean hasEnv = ov.extraEnv != null && !ov.extraEnv.trim().isEmpty();
            if (!hasArgs && !hasEnv) continue;
            StringBuilder sb = new StringBuilder(e.getKey());
            if (hasArgs) sb.append("\n  extraArgs: ").append(ov.extraArgs.trim());
            if (hasEnv) sb.append("\n  extraEnv: ").append(ov.extraEnv.trim().replace("\n", "; "));
            lines.add(sb.toString());
        }
        for (TemplateLogic.TemplateCustomApp ca : template.customApps) {
            if (ca == null || !ca.isValid()) continue;
            lines.add(ca.name + " (" + ca.key + ")\n  exec: " + ca.exec
                + (ca.workDir != null && !ca.workDir.isEmpty() ? ("\n  workDir: " + ca.workDir) : ""));
        }
        return lines;
    }

    private static void stepTrustSourcesAndCaches(Activity act, UiKit.Palette p, Instance inst,
                                                  TemplateLogic.TemplateSpec template, boolean isNewInstance,
                                                  Consumer<Boolean> done) {
        Context app = act.getApplicationContext();
        List<MirrorLogic.ExtraCacheSpec> curCaches = Distro.getExtraCaches(app);
        List<NixStoreLogic.SourceSpec> curSources = NixStoreRepo.allSources(app);

        Map<String, String> existingCacheIdMap = new HashMap<>();
        List<TemplateLogic.TemplateCache> pendingCaches = new ArrayList<>();
        List<String> cacheReasons = new ArrayList<>();
        for (TemplateLogic.TemplateCache tc : template.extraCaches) {
            if (tc == null || !tc.isValid()) continue;
            MirrorLogic.ExtraCacheSpec ex = MirrorLogic.findExtraCacheByUrl(curCaches, tc.url, null);
            if (ex == null) {
                pendingCaches.add(tc);
                cacheReasons.add("新增缓存与公钥");
            } else if (!ex.builtin && !tc.publicKey.equals(ex.publicKey)) {
                pendingCaches.add(tc);
                cacheReasons.add("公钥与本地配置不同（将替换）");
            } else if (!ex.enabled) {
                pendingCaches.add(tc);
                cacheReasons.add("重新启用本地已停用的缓存");
            } else if (!tc.id.isEmpty()) {
                existingCacheIdMap.put(tc.id, ex.id);
            }
        }

        Map<String, String> sourceIdMap = new HashMap<>();
        List<TemplateLogic.TemplateSource> pendingSources = new ArrayList<>();
        for (TemplateLogic.TemplateSource ts : template.sources) {
            if (ts == null || !ts.isValid()) continue;
            NixStoreLogic.SourceSpec matchByUrl = findSourceByFlakeUrl(curSources, ts.flakeUrl);
            if (matchByUrl != null) {
                sourceIdMap.put(ts.id, matchByUrl.id);
                continue;
            }
            pendingSources.add(ts);
        }

        List<String> execLines = collectExecutableOverrides(template);
        if (pendingCaches.isEmpty() && pendingSources.isEmpty() && execLines.isEmpty()) {
            stepAfterTrust(act, p, inst, template, sourceIdMap, isNewInstance, done);
            return;
        }

        LinearLayout body = new LinearLayout(act);
        body.setOrientation(LinearLayout.VERTICAL);

        TextView warn = UiKit.text(act,
            "此模板包含第三方源/缓存或可影响应用启动命令的参数。请逐条核实以下内容安全可信后再继续：",
            13.5f, p.textSecondary, UiKit.SANS);
        warn.setLineSpacing(dp(act, 2), 1f);
        body.addView(warn);

        if (!pendingCaches.isEmpty()) {
            TextView ch = UiKit.text(act, "额外二进制缓存 (" + pendingCaches.size() + ")", 13f, p.textPrimary, UiKit.SANS_BOLD);
            ch.setPadding(0, dp(act, 12), 0, dp(act, 6));
            body.addView(ch);
            for (int i = 0; i < pendingCaches.size(); i++) {
                TemplateLogic.TemplateCache tc = pendingCaches.get(i);
                LinearLayout box = new LinearLayout(act);
                box.setOrientation(LinearLayout.VERTICAL);
                box.setBackground(UiKit.roundRect(act, p.bg, 12f));
                box.setPadding(dp(act, 12), dp(act, 10), dp(act, 12), dp(act, 10));
                box.addView(UiKit.text(act, tc.displayName() + " · " + cacheReasons.get(i),
                    13f, p.textPrimary, UiKit.SANS_MED));
                TextView urlTv = UiKit.text(act, "URL: " + tc.url, 12f, p.textSecondary, Typeface.MONOSPACE);
                urlTv.setPadding(0, dp(act, 4), 0, 0);
                box.addView(urlTv);
                TextView keyTv = UiKit.text(act, "公钥: " + tc.publicKey, 11.5f, p.danger, Typeface.MONOSPACE);
                keyTv.setPadding(0, dp(act, 3), 0, 0);
                box.addView(keyTv);
                body.addView(box, UiKit.lpMatchWrap(act, 0, 8));
            }
        }

        if (!pendingSources.isEmpty()) {
            TextView sh = UiKit.text(act, "自定义软件源 (" + pendingSources.size() + ")", 13f, p.textPrimary, UiKit.SANS_BOLD);
            sh.setPadding(0, dp(act, 8), 0, dp(act, 6));
            body.addView(sh);
            for (TemplateLogic.TemplateSource ts : pendingSources) {
                LinearLayout box = new LinearLayout(act);
                box.setOrientation(LinearLayout.VERTICAL);
                box.setBackground(UiKit.roundRect(act, p.bg, 12f));
                box.setPadding(dp(act, 12), dp(act, 10), dp(act, 12), dp(act, 10));
                box.addView(UiKit.text(act, ts.name + " (" + ts.id + ")", 13f, p.textPrimary, UiKit.SANS_MED));
                TextView flTv = UiKit.text(act, ts.flakeUrl, 12f, p.textSecondary, Typeface.MONOSPACE);
                flTv.setPadding(0, dp(act, 3), 0, 0);
                box.addView(flTv);
                body.addView(box, UiKit.lpMatchWrap(act, 0, 8));
            }
        }

        if (!execLines.isEmpty()) {
            TextView eh = UiKit.text(act, "自定义启动命令 / 参数 / 环境变量 (" + execLines.size() + ")",
                13f, p.danger, UiKit.SANS_BOLD);
            eh.setPadding(0, dp(act, 8), 0, dp(act, 6));
            body.addView(eh);
            for (String line : execLines) {
                TextView tv = UiKit.text(act, line, 11.5f, p.textPrimary, Typeface.MONOSPACE);
                tv.setBackground(UiKit.roundRect(act, p.dangerSoft, 10f));
                tv.setPadding(dp(act, 10), dp(act, 8), dp(act, 10), dp(act, 8));
                body.addView(tv, UiKit.lpMatchWrap(act, 0, 6));
            }
        }

        ScrollView sv = UiKit.cappedScrollView(act, 0.52f);
        sv.addView(body);
        UiKit.StyledDialog sd = UiKit.styledDialog(act, p, "确认信任模板配置？", sv);
        sd.dialog.setCancelable(false);
        sd.addAction(isNewInstance ? "跳过模板" : "取消", p.surfaceMuted, p.textSecondary, p.surfacePressed, () -> {
            sd.dismiss();
            done.accept(false);
        });
        sd.addAction("信任并继续", p.accentSoft, p.accentText, p.accentPressed, () -> {
            sd.dismiss();
            if (!pendingCaches.isEmpty() || !pendingSources.isEmpty()) {
                Map<String, String> cacheIdMap = new HashMap<>(existingCacheIdMap);
                cacheIdMap.putAll(mergeApprovedCaches(app, pendingCaches));
                mergeApprovedSources(app, pendingSources, cacheIdMap, sourceIdMap);
                Distro.syncRuntimeConfig(app, inst);
                if (Distro.isSyncMirrorsEnabled(app)) {
                    Thread syncT = new Thread(() -> Distro.syncAllInstalled(app), "SyncTemplateCaches");
                    syncT.setDaemon(true);
                    syncT.start();
                }
            }
            stepAfterTrust(act, p, inst, template, sourceIdMap, isNewInstance, done);
        });
        sd.show();
    }

    private static NixStoreLogic.SourceSpec findSourceByFlakeUrl(List<NixStoreLogic.SourceSpec> all, String flakeUrl) {
        if (flakeUrl == null || flakeUrl.isEmpty()) return null;
        for (NixStoreLogic.SourceSpec s : all) {
            if (s != null && s.isFlake() && flakeUrl.equalsIgnoreCase(s.flakeUrl)) return s;
        }
        return null;
    }

    private static Map<String, String> mergeApprovedCaches(Context app, List<TemplateLogic.TemplateCache> pending) {
        Map<String, String> idMap = new HashMap<>();
        if (pending.isEmpty()) return idMap;
        List<MirrorLogic.ExtraCacheSpec> list = Distro.getExtraCaches(app);
        for (TemplateLogic.TemplateCache tc : pending) {
            MirrorLogic.ExtraCacheSpec ex = MirrorLogic.findExtraCacheByUrl(list, tc.url, null);
            if (ex != null) {
                if (!ex.builtin) {
                    for (int i = 0; i < list.size(); i++) {
                        if (list.get(i).id.equals(ex.id)) {
                            list.set(i, new MirrorLogic.ExtraCacheSpec(
                                ex.id, !tc.name.isEmpty() ? tc.name : ex.name, tc.url, tc.publicKey,
                                tc.priority > 0 ? tc.priority : ex.priority, true, false));
                            break;
                        }
                    }
                } else {
                    for (int i = 0; i < list.size(); i++) {
                        if (list.get(i).id.equals(ex.id)) {
                            list.set(i, new MirrorLogic.ExtraCacheSpec(
                                ex.id, ex.name, ex.url, ex.publicKey, ex.priority, true, true));
                            break;
                        }
                    }
                }
                if (!tc.id.isEmpty()) idMap.put(tc.id, ex.id);
            } else {
                String newId = uniqueCacheId(list, !tc.id.isEmpty() ? tc.id : tc.displayName());
                list.add(new MirrorLogic.ExtraCacheSpec(newId, tc.name, tc.url, tc.publicKey, tc.priority, true, false));
                if (!tc.id.isEmpty()) idMap.put(tc.id, newId);
            }
        }
        Distro.saveExtraCaches(app, list);
        return idMap;
    }

    private static String uniqueCacheId(List<MirrorLogic.ExtraCacheSpec> list, String raw) {
        String base = TemplateLogic.safeTemplateId(raw);
        if (base.isEmpty() || MirrorLogic.isBuiltinExtraCacheId(base)) base = "cache";
        String cand = base;
        int n = 2;
        while (MirrorLogic.isBuiltinExtraCacheId(cand) || MirrorLogic.findExtraCacheById(list, cand) != null) {
            cand = base + "-" + (n++);
        }
        return cand;
    }

    private static void mergeApprovedSources(Context app, List<TemplateLogic.TemplateSource> pending,
                                             Map<String, String> cacheIdMap, Map<String, String> sourceIdMap) {
        if (pending.isEmpty()) return;
        List<NixStoreLogic.SourceSpec> custom = Distro.getCustomSources(app);
        for (TemplateLogic.TemplateSource ts : pending) {
            String resolvedCacheId = "";
            if (!ts.cacheId.isEmpty()) {
                String mapped = cacheIdMap.get(ts.cacheId);
                if (mapped != null) resolvedCacheId = mapped;
                else if (MirrorLogic.findExtraCacheById(Distro.getExtraCaches(app), ts.cacheId) != null) {
                    resolvedCacheId = ts.cacheId;
                }
            }
            String targetId = uniqueSourceId(custom, ts.id);
            NixStoreLogic.SourceSpec spec = new NixStoreLogic.SourceSpec(
                targetId, ts.name, NixStoreLogic.SOURCE_TYPE_FLAKE,
                ts.flakeUrl, ts.indexUrl, ts.attrStripPrefix, resolvedCacheId, false);
            custom.add(spec);
            sourceIdMap.put(ts.id, targetId);
        }
        Distro.saveCustomSources(app, custom);
    }

    private static String uniqueSourceId(List<NixStoreLogic.SourceSpec> list, String desired) {
        String base = NixStoreLogic.sanitizeSourceId(desired);
        if (base.isEmpty() || NixStoreLogic.isBuiltinSourceId(base)) base = "src";
        String cand = base;
        int n = 2;
        while (true) {
            boolean used = NixStoreLogic.isBuiltinSourceId(cand);
            if (!used) {
                for (NixStoreLogic.SourceSpec s : list) if (s.id.equals(cand)) { used = true; break; }
            }
            if (!used) return cand;
            cand = base + "-" + (n++);
        }
    }

    /* ======================== STEP 2 & 3: SETTINGS MERGE + PREFLIGHT ======================== */

    private static void stepAfterTrust(Activity act, UiKit.Palette p, Instance inst,
                                       TemplateLogic.TemplateSpec template, Map<String, String> sourceIdMap,
                                       boolean isNewInstance, Consumer<Boolean> done) {
        Context app = act.getApplicationContext();
        boolean settingsApplied = false;
        if (isNewInstance && template.hasPortableSettings()) {
            applyPortableSettings(app, inst, template);
            settingsApplied = true;
        }
        if (template.packages.isEmpty()) {
            if (!isNewInstance && template.hasPortableSettings()) {
                confirmAndApplySettingsOnly(act, p, inst, template, done);
            } else {
                done.accept(settingsApplied);
            }
            return;
        }
        startPreflight(act, p, inst, template, sourceIdMap, isNewInstance, settingsApplied, done);
    }

    private static void confirmAndApplySettingsOnly(Activity act, UiKit.Palette p, Instance inst,
                                                    TemplateLogic.TemplateSpec template, Consumer<Boolean> done) {
        String summary = describePortableSettings(template);
        TextView tv = UiKit.text(act,
            "该模板不含需安装的新软件包，是否增量合入以下实例配置（不会卸载已有软件）：\n\n" + summary,
            14f, p.textSecondary, UiKit.SANS);
        tv.setLineSpacing(dp(act, 3), 1f);
        UiKit.StyledDialog sd = UiKit.styledDialog(act, p, "合入模板配置", tv);
        sd.dialog.setCancelable(false);
        sd.addAction("取消", p.surfaceMuted, p.textSecondary, p.surfacePressed, () -> {
            sd.dismiss();
            done.accept(false);
        });
        sd.addAction("合入配置", p.accentSoft, p.accentText, p.accentPressed, () -> {
            sd.dismiss();
            applyPortableSettings(act.getApplicationContext(), inst, template);
            Toast.makeText(act, "已合入模板配置", Toast.LENGTH_SHORT).show();
            done.accept(true);
        });
        sd.show();
    }

    static void applyPortableSettings(Context app, Instance inst, TemplateLogic.TemplateSpec template) {
        if (inst == null || template == null) return;
        boolean changed = false;
        if (template.lang != null && !template.lang.isEmpty()) {
            inst.lang = template.lang;
            changed = true;
        }
        if (template.zink != null) { inst.zink = template.zink; changed = true; }
        if (template.compatGlycin != null) { inst.compatGlycin = template.compatGlycin; changed = true; }
        if (template.compatSandbox != null) { inst.compatSandbox = template.compatSandbox; changed = true; }
        if (template.scale120 > 0) { inst.scale120 = DesktopLogic.clampScale120(template.scale120); changed = true; }
        if (template.shell != null && !template.shell.isEmpty()) {
            File shFile = new File(inst.rootfsDir(), template.shell.substring(1));
            if ("/bin/bash".equals(template.shell) || "/bin/sh".equals(template.shell) || shFile.exists()) {
                inst.shell = template.shell;
                changed = true;
            }
        }
        for (Map.Entry<String, TemplateLogic.TemplateAppOverride> e : template.appOverrides.entrySet()) {
            if (e.getKey() != null && !e.getKey().isEmpty() && e.getValue() != null && !e.getValue().isEmpty()) {
                inst.appOverrides.put(e.getKey(), TemplateStore.toInstanceOverride(e.getValue()));
                changed = true;
            }
        }
        for (TemplateLogic.TemplateCustomApp ca : template.customApps) {
            if (ca == null || !ca.isValid()) continue;
            boolean replaced = false;
            for (int i = 0; i < inst.customApps.size(); i++) {
                if (ca.key.equals(inst.customApps.get(i).key)) {
                    inst.customApps.set(i, TemplateStore.toInstanceCustomApp(ca));
                    replaced = true;
                    break;
                }
            }
            if (!replaced) inst.customApps.add(TemplateStore.toInstanceCustomApp(ca));
            changed = true;
        }
        if (changed) {
            InstanceStore.save(app);
            Distro.syncRuntimeConfig(app, inst);
            WaylandServer.refreshAppOverrides(inst);
            AppCatalog.invalidate(inst.id);
        }
    }

    static String describePortableSettings(TemplateLogic.TemplateSpec t) {
        List<String> parts = new ArrayList<>();
        if (t.lang != null && !t.lang.isEmpty()) parts.add("LANG=" + t.lang);
        if (t.scale120 > 0) parts.add("缩放 " + DesktopLogic.formatScale(t.scale120));
        if (t.zink != null) parts.add("Zink=" + (t.zink ? "开" : "关"));
        if (t.compatGlycin != null) parts.add("禁用 Glycin 沙盒=" + (t.compatGlycin ? "开" : "关"));
        if (t.compatSandbox != null) parts.add("禁用浏览器沙盒=" + (t.compatSandbox ? "开" : "关"));
        if (t.shell != null && !t.shell.isEmpty()) parts.add("Shell=" + t.shell);
        if (!t.appOverrides.isEmpty()) parts.add(t.appOverrides.size() + " 项应用覆写");
        if (!t.customApps.isEmpty()) parts.add(t.customApps.size() + " 个自定义应用");
        return String.join(" · ", parts);
    }

    private static void startPreflight(Activity act, UiKit.Palette p, Instance inst,
                                       TemplateLogic.TemplateSpec template, Map<String, String> sourceIdMap,
                                       boolean isNewInstance, boolean settingsApplied, Consumer<Boolean> done) {
        Context app = act.getApplicationContext();
        String nixSystem = NixStoreRepo.currentSystem();
        TemplateLogic.SystemFilterResult sysRes = TemplateLogic.filterPackagesForSystem(template.packages, nixSystem);

        Distro.CancelToken cancel = new Distro.CancelToken();
        UiKit.ProgressDialog pd = UiKit.styledProgressDialog(act, p, "正在预检模板软件包",
            "检查已安装软件包与共享 /nix 缓存...", () -> {
                cancel.cancel();
            });

        Thread worker = new Thread(() -> {
            try {
                List<NixStoreLogic.InstalledPkg> installed = NixStoreRepo.listInstalled(app, inst);
                Set<String> installedAttrs = TemplateLogic.collectInstalledAttrs(installed);
                TemplateLogic.MissingFilterResult missRes = TemplateLogic.selectMissingPackages(sysRes.supported, installedAttrs);

                if (missRes.missing.isEmpty()) {
                    act.runOnUiThread(() -> {
                        pd.dismiss();
                        if (act.isFinishing() || act.isDestroyed()) return;
                        if (!isNewInstance && template.hasPortableSettings()) {
                            confirmAndApplySettingsOnly(act, p, inst, template, done);
                        } else {
                            String msg = "模板中的软件包已全部安装"
                                + (sysRes.skippedUnsupported.isEmpty() ? ""
                                    : ("（另跳过 " + sysRes.skippedUnsupported.size() + " 个不支持当前架构的包）"));
                            Toast.makeText(act, msg, Toast.LENGTH_LONG).show();
                            done.accept(settingsApplied);
                        }
                    });
                    return;
                }

                List<NixStoreLogic.SourceSpec> allSources = NixStoreRepo.allSources(app);
                Map<String, NixStoreLogic.SourceSpec> sourceById = new HashMap<>();
                for (NixStoreLogic.SourceSpec s : allSources) sourceById.put(s.id, s);

                List<PreflightItem> items = new ArrayList<>();
                int total = missRes.missing.size();
                for (int i = 0; i < total; i++) {
                    cancel.check();
                    TemplateLogic.TemplatePkg pkg = missRes.missing.get(i);
                    int idx = i + 1;
                    int pct = Math.max(5, (i * 100) / total);
                    act.runOnUiThread(() -> {
                        if (!act.isFinishing() && !act.isDestroyed() && pd.isShowing()) {
                            pd.update("预检 (" + idx + "/" + total + ")：" + pkg.attr, pct);
                        }
                    });

                    String effSid = sourceIdMap.getOrDefault(pkg.sourceId, pkg.sourceId);
                    NixStoreLogic.SourceSpec spec = sourceById.get(effSid);
                    if (spec == null) {
                        items.add(new PreflightItem(pkg, null, null, null, false, STATUS_ERROR,
                            "找不到软件源：" + effSid));
                        continue;
                    }
                    NixStoreLogic.SourceState src = NixStoreRepo.loadSource(app, spec.id);
                    String flakeRef = NixStoreRepo.resolveFlakeRef(app, spec, src);
                    if (flakeRef.isEmpty()) {
                        items.add(new PreflightItem(pkg, spec, src, null, false, STATUS_ERROR,
                            "软件源 " + spec.name + " 尚未拉取，请先在商店刷新源"));
                        continue;
                    }

                    try {
                        NixStoreLogic.DryRunPlan plan = NixStoreRepo.probePackage(
                            app, inst, spec, src, flakeRef, pkg.attr, false, cancel,
                            line -> act.runOnUiThread(() -> {
                                if (!act.isFinishing() && !act.isDestroyed() && pd.isShowing()) {
                                    pd.update("预检 (" + idx + "/" + total + ") " + pkg.attr + "\n" + line, pct);
                                }
                            }));
                        boolean needsUnfree = plan.unfreeBlocked || pkg.allowUnfree;
                        if (plan.unfreeBlocked) {
                            plan = NixStoreRepo.probePackage(
                                app, inst, spec, src, flakeRef, pkg.attr, true, cancel, null);
                        }
                        if (!plan.error.isEmpty()) {
                            items.add(new PreflightItem(pkg, spec, src, plan, needsUnfree, STATUS_ERROR, plan.error));
                        } else if (!plan.toBuild.isEmpty()) {
                            items.add(new PreflightItem(pkg, spec, src, plan, needsUnfree, STATUS_NEEDS_BUILD,
                                "需本地编译 " + plan.toBuild.size() + " 项（默认 --max-jobs 0 跳过）"));
                        } else if (needsUnfree) {
                            String sz = plan.isAlreadyInStore() ? "已在共享存储"
                                : (plan.fetchSummary.isEmpty() ? ("下载 " + plan.toFetch.size() + " 项") : plan.fetchSummary);
                            items.add(new PreflightItem(pkg, spec, src, plan, true, STATUS_UNFREE,
                                "非自由软件 (unfree) · " + sz));
                        } else {
                            String sz = plan.isAlreadyInStore() ? "已在共享存储（无需下载）"
                                : ("缓存命中 · " + (plan.fetchSummary.isEmpty()
                                    ? ("下载 " + plan.toFetch.size() + " 项") : plan.fetchSummary));
                            items.add(new PreflightItem(pkg, spec, src, plan, false, STATUS_READY, sz));
                        }
                    } catch (Distro.CancelledException ce) {
                        throw ce;
                    } catch (Throwable t) {
                        items.add(new PreflightItem(pkg, spec, src, null, false, STATUS_ERROR,
                            t.getMessage() != null ? t.getMessage() : t.toString()));
                    }
                }

                act.runOnUiThread(() -> {
                    pd.dismiss();
                    if (act.isFinishing() || act.isDestroyed()) return;
                    showPreflightDialog(act, p, inst, template, items,
                        missRes.alreadyInstalled, sysRes.skippedUnsupported, isNewInstance, settingsApplied, done);
                });
            } catch (Distro.CancelledException ignored) {
                act.runOnUiThread(() -> {
                    pd.dismiss();
                    if (!act.isFinishing() && !act.isDestroyed()) {
                        Toast.makeText(act, "已取消模板预检", Toast.LENGTH_SHORT).show();
                        done.accept(settingsApplied);
                    }
                });
            } catch (Throwable t) {
                String msg = t.getMessage() != null ? t.getMessage() : t.toString();
                act.runOnUiThread(() -> {
                    pd.dismiss();
                    if (!act.isFinishing() && !act.isDestroyed()) {
                        TextView tv = UiKit.text(act, msg, 14f, p.textSecondary, UiKit.SANS);
                        tv.setLineSpacing(dp(act, 3), 1f);
                        UiKit.StyledDialog sd = UiKit.styledDialog(act, p, "预检失败", tv);
                        sd.dialog.setCancelable(false);
                        sd.addAction("确定", p.accentSoft, p.accentText, p.accentPressed, () -> {
                            sd.dismiss();
                            done.accept(settingsApplied);
                        });
                        sd.show();
                    }
                });
            }
        }, "TemplatePreflight");
        worker.setDaemon(true);
        worker.start();
    }

    private static void showPreflightDialog(Activity act, UiKit.Palette p, Instance inst,
                                            TemplateLogic.TemplateSpec template, List<PreflightItem> items,
                                            List<TemplateLogic.TemplatePkg> alreadyInstalled,
                                            List<TemplateLogic.TemplatePkg> archSkipped,
                                            boolean isNewInstance, boolean settingsApplied,
                                            Consumer<Boolean> done) {
        int readyCnt = 0, unfreeCnt = 0, skipCnt = 0;
        for (PreflightItem it : items) {
            if (it.status == STATUS_READY) readyCnt++;
            else if (it.status == STATUS_UNFREE) unfreeCnt++;
            else skipCnt++;
        }

        LinearLayout body = new LinearLayout(act);
        body.setOrientation(LinearLayout.VERTICAL);

        StringBuilder meta = new StringBuilder();
        meta.append("模板：").append(template.name).append(" · 目标实例：").append(inst.name);
        meta.append("\n就绪 ").append(readyCnt).append(" 项");
        if (unfreeCnt > 0) meta.append(" · 需确认 unfree ").append(unfreeCnt).append(" 项");
        if (!alreadyInstalled.isEmpty()) meta.append(" · 已安装跳过 ").append(alreadyInstalled.size()).append(" 项");
        if (!archSkipped.isEmpty()) meta.append(" · 架构不适用 ").append(archSkipped.size()).append(" 项");
        if (skipCnt > 0) meta.append(" · 不可用/需编译跳过 ").append(skipCnt).append(" 项");
        TextView metaTv = UiKit.text(act, meta.toString(), 13f, p.textSecondary, UiKit.SANS);
        metaTv.setLineSpacing(dp(act, 2), 1f);
        body.addView(metaTv);

        LinearLayout listCard = UiKit.groupedCard(act, p);
        listCard.setBackground(UiKit.roundRect(act, p.bg, 14f));
        for (int i = 0; i < items.size(); i++) {
            if (i > 0) listCard.addView(UiKit.hairline(act, p, 14));
            PreflightItem it = items.get(i);
            LinearLayout row = new LinearLayout(act);
            row.setOrientation(LinearLayout.VERTICAL);
            row.setPadding(dp(act, 12), dp(act, 10), dp(act, 12), dp(act, 10));

            LinearLayout head = new LinearLayout(act);
            head.setOrientation(LinearLayout.HORIZONTAL);
            head.setGravity(Gravity.CENTER_VERTICAL);
            TextView attrTv = UiKit.text(act, it.pkg.attr, 13.5f, p.textPrimary, Typeface.MONOSPACE);
            head.addView(attrTv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            String pillLbl;
            int pillBg, pillFg;
            if (it.status == STATUS_READY) {
                pillLbl = "就绪"; pillBg = p.greenPill; pillFg = p.greenPillText;
            } else if (it.status == STATUS_UNFREE) {
                pillLbl = "unfree"; pillBg = p.accentSoft; pillFg = p.accentText;
            } else if (it.status == STATUS_NEEDS_BUILD) {
                pillLbl = "需编译跳过"; pillBg = p.dangerSoft; pillFg = p.danger;
            } else {
                pillLbl = "跳过"; pillBg = p.dangerSoft; pillFg = p.danger;
            }
            head.addView(UiKit.pill(act, pillLbl, pillBg, pillFg, 0, 20, 10.5f, 999f));
            row.addView(head);

            String srcNote = NixStoreLogic.DEFAULT_SOURCE_ID.equals(it.pkg.sourceId) ? "" : ("[" + it.pkg.sourceId + "] ");
            TextView subTv = UiKit.text(act, srcNote + it.note, 12f,
                (it.status == STATUS_ERROR || it.status == STATUS_NEEDS_BUILD) ? p.danger : p.textSecondary, UiKit.SANS);
            subTv.setPadding(0, dp(act, 3), 0, 0);
            row.addView(subTv);
            listCard.addView(row);
        }
        body.addView(listCard, UiKit.lpMatchWrap(act, 10, 0));

        if (!archSkipped.isEmpty()) {
            StringBuilder sb = new StringBuilder("不支持当前架构（").append(NixStoreRepo.currentSystem()).append("）已跳过：");
            for (int i = 0; i < archSkipped.size(); i++) {
                if (i > 0) sb.append(", ");
                sb.append(archSkipped.get(i).attr);
            }
            TextView archTv = UiKit.text(act, sb.toString(), 12f, p.textTertiary, UiKit.SANS);
            archTv.setPadding(dp(act, 2), dp(act, 8), dp(act, 2), 0);
            body.addView(archTv);
        }

        final CheckBox unfreeCb;
        if (unfreeCnt > 0) {
            unfreeCb = new CheckBox(act);
            unfreeCb.setText("允许安装上述 " + unfreeCnt + " 个非自由软件 (unfree)");
            unfreeCb.setTextColor(p.textPrimary);
            unfreeCb.setTextSize(13f);
            unfreeCb.setChecked(false);
            body.addView(unfreeCb, UiKit.lpMatchWrap(act, 10, 0));
        } else {
            unfreeCb = null;
        }

        final CheckBox mergeSettingsCb;
        if (!isNewInstance && template.hasPortableSettings()) {
            mergeSettingsCb = new CheckBox(act);
            mergeSettingsCb.setText("同时合入模板实例参数（" + describePortableSettings(template) + "）");
            mergeSettingsCb.setTextColor(p.textPrimary);
            mergeSettingsCb.setTextSize(13f);
            mergeSettingsCb.setChecked(true);
            body.addView(mergeSettingsCb, UiKit.lpMatchWrap(act, 8, 0));
        } else {
            mergeSettingsCb = null;
        }

        TextView guardNote = UiKit.text(act,
            "安装默认使用 --max-jobs 0 严禁手机本地编译；单包失败不影响已安装软件与实例本身。",
            11.5f, p.textTertiary, UiKit.SANS);
        guardNote.setPadding(dp(act, 2), dp(act, 8), dp(act, 2), 0);
        body.addView(guardNote);

        ScrollView sv = UiKit.cappedScrollView(act, 0.56f);
        sv.addView(body);

        UiKit.StyledDialog sd = UiKit.styledDialog(act, p, "确认批量安装", sv);
        sd.dialog.setCancelable(false);
        sd.addAction(isNewInstance ? "稍后安装" : "取消", p.surfaceMuted, p.textSecondary, p.surfacePressed, () -> {
            sd.dismiss();
            done.accept(settingsApplied);
        });

        final LinearLayout[] installBtnRef = { null };
        final int finalReadyCnt = readyCnt;
        final int finalUnfreeCnt = unfreeCnt;
        Runnable syncBtn = () -> {
            boolean allowUnfree = unfreeCb != null && unfreeCb.isChecked();
            boolean applySet = mergeSettingsCb != null && mergeSettingsCb.isChecked();
            int n = finalReadyCnt + (allowUnfree ? finalUnfreeCnt : 0);
            LinearLayout btn = installBtnRef[0];
            if (btn == null) return;
            TextView tv = (TextView) btn.getChildAt(btn.getChildCount() - 1);
            if (n > 0) {
                tv.setText("开始安装 (" + n + ")");
                btn.setEnabled(true);
                btn.setAlpha(1f);
            } else if (applySet) {
                tv.setText("仅合入设置");
                btn.setEnabled(true);
                btn.setAlpha(1f);
            } else {
                tv.setText("无可安装包");
                btn.setEnabled(false);
                btn.setAlpha(0.5f);
            }
        };

        installBtnRef[0] = sd.addAction("开始安装", p.accentSoft, p.accentText, p.accentPressed, () -> {
            boolean allowUnfree = unfreeCb != null && unfreeCb.isChecked();
            boolean applySet = mergeSettingsCb != null && mergeSettingsCb.isChecked();
            List<PreflightItem> toInstall = new ArrayList<>();
            List<String> skipped = new ArrayList<>();
            for (TemplateLogic.TemplatePkg a : alreadyInstalled) skipped.add(a.attr + "（已安装）");
            for (TemplateLogic.TemplatePkg a : archSkipped) skipped.add(a.attr + "（不支持当前架构）");
            for (PreflightItem it : items) {
                if (it.status == STATUS_READY) toInstall.add(it);
                else if (it.status == STATUS_UNFREE) {
                    if (allowUnfree) toInstall.add(it);
                    else skipped.add(it.pkg.attr + "（未勾选允许 unfree）");
                } else {
                    skipped.add(it.pkg.attr + "（" + it.note + "）");
                }
            }
            sd.dismiss();
            if (applySet) applyPortableSettings(act.getApplicationContext(), inst, template);
            if (toInstall.isEmpty()) {
                if (applySet) Toast.makeText(act, "已合入模板设置", Toast.LENGTH_SHORT).show();
                done.accept(settingsApplied || applySet);
                return;
            }
            executeBatchInstall(act, p, inst, template.name, toInstall, new ArrayList<>(), skipped,
                settingsApplied || applySet, done);
        });
        if (unfreeCb != null) unfreeCb.setOnCheckedChangeListener((b, c) -> syncBtn.run());
        if (mergeSettingsCb != null) mergeSettingsCb.setOnCheckedChangeListener((b, c) -> syncBtn.run());
        syncBtn.run();
        sd.show();
    }

    /* ======================== BATCH INSTALL & RETRY ======================== */

    private static void executeBatchInstall(Activity act, UiKit.Palette p, Instance inst, String templateName,
                                            List<PreflightItem> queue, List<String> prevSucceeded,
                                            List<String> skipped, boolean settingsApplied, Consumer<Boolean> done) {
        Context app = act.getApplicationContext();
        Distro.CancelToken cancel = new Distro.CancelToken();
        UiKit.ProgressDialog pd = UiKit.styledProgressDialog(act, p, "正在应用模板",
            "准备安装 " + queue.size() + " 个软件包...", cancel::cancel);

        Thread worker = new Thread(() -> {
            List<String> succeeded = new ArrayList<>(prevSucceeded);
            List<FailedInstall> failed = new ArrayList<>();
            boolean cancelled = false;
            int total = queue.size();

            for (int i = 0; i < total; i++) {
                if (cancel.isCancelled()) {
                    cancelled = true;
                    for (int j = i; j < total; j++) {
                        failed.add(new FailedInstall(queue.get(j), "已取消"));
                    }
                    break;
                }
                PreflightItem it = queue.get(i);
                int idx = i + 1;
                int basePct = (i * 100) / total;
                act.runOnUiThread(() -> {
                    if (!act.isFinishing() && !act.isDestroyed() && pd.isShowing()) {
                        pd.update("正在安装 (" + idx + "/" + total + ")：" + it.pkg.attr, Math.max(5, basePct));
                    }
                });
                try {
                    String flakeRef = NixStoreRepo.resolveFlakeRef(app, it.spec, it.src);
                    boolean primaryOnly = it.plan != null && !it.plan.usedFallback;
                    boolean allowFallback = it.plan != null && !it.plan.skippedCaches.isEmpty();
                    NixStoreRepo.installPackage(
                        app, inst, it.spec, it.src, flakeRef, it.pkg.attr, "",
                        false /* strict --max-jobs 0 */, it.requiresUnfreeConsent,
                        primaryOnly, allowFallback, cancel,
                        line -> act.runOnUiThread(() -> {
                            if (!act.isFinishing() && !act.isDestroyed() && pd.isShowing()) {
                                pd.update("正在安装 (" + idx + "/" + total + ") " + it.pkg.attr + "\n" + line,
                                    Math.max(5, basePct));
                            }
                        }));
                    succeeded.add(it.pkg.attr);
                } catch (Distro.CancelledException ce) {
                    cancelled = true;
                    for (int j = i; j < total; j++) {
                        failed.add(new FailedInstall(queue.get(j), "已取消"));
                    }
                    break;
                } catch (Throwable t) {
                    String err = t.getMessage() != null ? t.getMessage() : t.toString();
                    failed.add(new FailedInstall(it, err));
                }
            }

            AppCatalog.invalidate(inst.id);
            Distro.syncRuntimeConfig(app, inst);

            boolean wasCancelled = cancelled;
            act.runOnUiThread(() -> {
                pd.dismiss();
                if (act.isFinishing() || act.isDestroyed()) return;
                showSummaryDialog(act, p, inst, templateName, succeeded, skipped, failed, wasCancelled,
                    settingsApplied, done);
            });
        }, "TemplateBatchInstall");
        worker.setDaemon(true);
        worker.start();
    }

    private static void showSummaryDialog(Activity act, UiKit.Palette p, Instance inst, String templateName,
                                          List<String> succeeded, List<String> skipped,
                                          List<FailedInstall> failed, boolean cancelled,
                                          boolean settingsApplied, Consumer<Boolean> done) {
        LinearLayout body = new LinearLayout(act);
        body.setOrientation(LinearLayout.VERTICAL);

        String header = (cancelled ? "安装已中止" : (failed.isEmpty() ? "模板应用完成" : "部分软件包安装失败"))
            + "\n成功 " + succeeded.size() + " 项"
            + (skipped.isEmpty() ? "" : (" · 跳过 " + skipped.size() + " 项"))
            + (failed.isEmpty() ? "" : (" · 失败 " + failed.size() + " 项"));
        TextView htv = UiKit.text(act, header, 13.5f, p.textSecondary, UiKit.SANS);
        htv.setLineSpacing(dp(act, 2), 1f);
        body.addView(htv);

        if (!succeeded.isEmpty()) {
            addSummaryBlock(act, p, body, "已安装 (" + succeeded.size() + ")", succeeded, p.greenPillText);
        }
        if (!failed.isEmpty()) {
            List<String> flines = new ArrayList<>(failed.size());
            for (FailedInstall f : failed) flines.add(f.item.pkg.attr + " — " + f.error);
            addSummaryBlock(act, p, body, "失败 (" + failed.size() + ")", flines, p.danger);
        }
        if (!skipped.isEmpty()) {
            addSummaryBlock(act, p, body, "跳过 (" + skipped.size() + ")", skipped, p.textSecondary);
        }

        ScrollView sv = UiKit.cappedScrollView(act, 0.55f);
        sv.addView(body);

        UiKit.StyledDialog sd = UiKit.styledDialog(act, p, templateName, sv);
        sd.dialog.setCancelable(false);
        if (!failed.isEmpty()) {
            sd.addAction("重试失败项", p.surfaceMuted, p.accentText, p.surfacePressed, () -> {
                sd.dismiss();
                List<PreflightItem> retryQueue = new ArrayList<>(failed.size());
                for (FailedInstall f : failed) retryQueue.add(f.item);
                executeBatchInstall(act, p, inst, templateName, retryQueue, succeeded, skipped, settingsApplied, done);
            });
        }
        sd.addAction("完成", p.accentSoft, p.accentText, p.accentPressed, () -> {
            sd.dismiss();
            done.accept(settingsApplied || !succeeded.isEmpty());
        });
        sd.show();
    }

    private static void addSummaryBlock(Activity act, UiKit.Palette p, LinearLayout parent,
                                        String title, List<String> lines, int textColor) {
        TextView hdr = UiKit.text(act, title, 12.5f, p.textPrimary, UiKit.SANS_BOLD);
        hdr.setPadding(0, dp(act, 12), 0, dp(act, 4));
        parent.addView(hdr);

        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < lines.size(); i++) {
            if (i > 0) sb.append('\n');
            sb.append("• ").append(lines.get(i));
        }
        TextView tv = UiKit.text(act, sb.toString(), 12f, textColor, Typeface.MONOSPACE);
        tv.setBackground(UiKit.roundRect(act, p.bg, 10f));
        tv.setPadding(dp(act, 10), dp(act, 8), dp(act, 10), dp(act, 8));
        parent.addView(tv, UiKit.lpMatchWrap(act, 0, 0));
    }

    private static int dp(Context ctx, float v) {
        return UiKit.dp(ctx, v);
    }
}
