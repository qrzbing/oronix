package today.honkai.oronix;

import android.app.Activity;
import android.content.Context;
import android.graphics.Typeface;
import android.os.Looper;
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
import java.util.Collections;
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
        final boolean allowLocalBuild;
        final int status;
        final String note;

        PreflightItem(TemplateLogic.TemplatePkg pkg, NixStoreLogic.SourceSpec spec,
                      NixStoreLogic.SourceState src, NixStoreLogic.DryRunPlan plan,
                      boolean requiresUnfreeConsent, int status, String note) {
            this(pkg, spec, src, plan, requiresUnfreeConsent, false, status, note);
        }

        PreflightItem(TemplateLogic.TemplatePkg pkg, NixStoreLogic.SourceSpec spec,
                      NixStoreLogic.SourceState src, NixStoreLogic.DryRunPlan plan,
                      boolean requiresUnfreeConsent, boolean allowLocalBuild, int status, String note) {
            this.pkg = pkg;
            this.spec = spec;
            this.src = src;
            this.plan = plan;
            this.requiresUnfreeConsent = requiresUnfreeConsent;
            this.allowLocalBuild = allowLocalBuild;
            this.status = status;
            this.note = note != null ? note : "";
        }
    }

    private static final class FailedInstall {
        final PreflightItem item;
        final String error;
        final ReliabilityMonitor.Incident sigkillIncident;

        FailedInstall(PreflightItem item, String error) {
            this(item, error, null);
        }

        FailedInstall(PreflightItem item, String error, ReliabilityMonitor.Incident sigkillIncident) {
            this.item = item;
            this.error = error != null ? error : I18n.t(S.tapply_unknown_error);
            this.sigkillIncident = sigkillIncident;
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
                Toast.makeText(act, I18n.t(S.tapply_nothing_to_apply), Toast.LENGTH_SHORT).show();
            }
            done.accept(false);
            return;
        }
        stepTrustSourcesAndCaches(act, p, inst, template, isNewInstance, done);
    }

    /* ======================== STEP 1: TRUST CONFIRMATION ======================== */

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
                cacheReasons.add(I18n.t(S.tapply_cache_reason_new));
            } else if (!ex.builtin && !tc.publicKey.equals(ex.publicKey)) {
                pendingCaches.add(tc);
                cacheReasons.add(I18n.t(S.tapply_cache_reason_key_diff));
            } else if (!ex.enabled) {
                pendingCaches.add(tc);
                cacheReasons.add(I18n.t(S.tapply_cache_reason_reenable));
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

        for (TemplateLogic.TemplateCache linked : TemplateLogic.collectDisabledLinkedCaches(
                template, NixStoreRepo.currentSystem(), curSources, curCaches, sourceIdMap, pendingCaches)) {
            pendingCaches.add(linked);
            cacheReasons.add(I18n.t(S.tapply_cache_reason_reenable));
        }

        boolean trustedBuiltin = template.builtin && TemplateLogic.isBuiltinId(template.id);
        List<String> execLines = trustedBuiltin
            ? Collections.emptyList()
            : TemplateLogic.collectExecutableOverrides(template);
        if (pendingCaches.isEmpty() && pendingSources.isEmpty() && execLines.isEmpty()) {
            stepAfterTrust(act, p, inst, template, sourceIdMap, isNewInstance, done);
            return;
        }

        LinearLayout body = new LinearLayout(act);
        body.setOrientation(LinearLayout.VERTICAL);

        TextView warn = UiKit.text(act, I18n.t(S.tapply_trust_warn),
            13.5f, p.textSecondary, UiKit.SANS);
        warn.setLineSpacing(dp(act, 2), 1f);
        body.addView(warn);

        if (!pendingCaches.isEmpty()) {
            TextView ch = UiKit.text(act, I18n.t(S.tapply_trust_caches_hdr, pendingCaches.size()), 13f, p.textPrimary, UiKit.SANS_BOLD);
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
                TextView keyTv = UiKit.text(act, I18n.t(S.tapply_trust_pubkey_line, tc.publicKey), 11.5f, p.danger, Typeface.MONOSPACE);
                keyTv.setPadding(0, dp(act, 3), 0, 0);
                box.addView(keyTv);
                body.addView(box, UiKit.lpMatchWrap(act, 0, 8));
            }
        }

        if (!pendingSources.isEmpty()) {
            TextView sh = UiKit.text(act, I18n.t(S.tapply_trust_sources_hdr, pendingSources.size()), 13f, p.textPrimary, UiKit.SANS_BOLD);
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
            TextView eh = UiKit.text(act, I18n.t(S.tapply_trust_exec_hdr, execLines.size()),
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
        UiKit.StyledDialog sd = UiKit.styledDialog(act, p, I18n.t(S.tapply_trust_title), sv);
        sd.dialog.setCancelable(false);
        sd.addAction(I18n.t(isNewInstance ? S.tapply_skip_template : S.common_cancel), p.surfaceMuted, p.textSecondary, p.surfacePressed, () -> {
            sd.dismiss();
            done.accept(false);
        });
        sd.addAction(I18n.t(S.tapply_trust_continue), p.accentSoft, p.accentText, p.accentPressed, () -> {
            sd.dismiss();
            if (!pendingCaches.isEmpty() || !pendingSources.isEmpty()) {
                Map<String, String> cacheIdMap = new HashMap<>(existingCacheIdMap);
                cacheIdMap.putAll(mergeApprovedCaches(app, pendingCaches));
                mergeApprovedSources(app, pendingSources, cacheIdMap, sourceIdMap);
                if (Distro.isSyncMirrorsEnabled(app)) {
                    Distro.syncAllInstalledAsync(app);
                } else {
                    Distro.syncRuntimeConfigAsync(app, inst);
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
        TextView tv = UiKit.text(act, I18n.t(S.tapply_settings_only_msg, summary),
            14f, p.textSecondary, UiKit.SANS);
        tv.setLineSpacing(dp(act, 3), 1f);
        UiKit.StyledDialog sd = UiKit.styledDialog(act, p, I18n.t(S.tapply_settings_only_title), tv);
        sd.dialog.setCancelable(false);
        sd.addAction(I18n.t(S.common_cancel), p.surfaceMuted, p.textSecondary, p.surfacePressed, () -> {
            sd.dismiss();
            done.accept(false);
        });
        sd.addAction(I18n.t(S.tapply_merge_settings_btn), p.accentSoft, p.accentText, p.accentPressed, () -> {
            sd.dismiss();
            applyPortableSettings(act.getApplicationContext(), inst, template);
            Toast.makeText(act, I18n.t(S.tapply_settings_merged), Toast.LENGTH_SHORT).show();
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
            boolean ok = "/bin/bash".equals(template.shell) || "/bin/sh".equals(template.shell);
            if (!ok) {
                File shFile = AppCatalog.resolveGuestPath(inst.rootfsDir(), template.shell);
                ok = shFile != null && shFile.isFile();
            }
            if (ok) {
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
            if (Looper.myLooper() == Looper.getMainLooper()) {
                Distro.syncRuntimeConfigAsync(app, inst);
            } else {
                Distro.syncRuntimeConfig(app, inst);
            }
            WaylandServer.refreshAppOverrides(inst);
            AppCatalog.invalidate(inst.id);
        }
    }

    static String describePortableSettings(TemplateLogic.TemplateSpec t) {
        List<String> parts = new ArrayList<>();
        if (t.lang != null && !t.lang.isEmpty()) parts.add("LANG=" + t.lang);
        if (t.scale120 > 0) parts.add(I18n.t(S.tapply_desc_scale, DesktopLogic.formatScale(t.scale120)));
        String on = I18n.t(S.tapply_desc_on), off = I18n.t(S.tapply_desc_off);
        if (t.zink != null) parts.add("Zink=" + (t.zink ? on : off));
        if (t.compatGlycin != null) parts.add(I18n.t(S.tapply_desc_glycin, t.compatGlycin ? on : off));
        if (t.compatSandbox != null) parts.add(I18n.t(S.tapply_desc_sandbox, t.compatSandbox ? on : off));
        if (t.shell != null && !t.shell.isEmpty()) parts.add("Shell=" + t.shell);
        if (!t.appOverrides.isEmpty()) {
            int n = t.appOverrides.size();
            parts.add(I18n.p(S.tapply_desc_overrides_one, S.tapply_desc_overrides_other, n, n));
        }
        if (!t.customApps.isEmpty()) {
            int n = t.customApps.size();
            parts.add(I18n.p(S.tapply_desc_custom_apps_one, S.tapply_desc_custom_apps_other, n, n));
        }
        return String.join(" · ", parts);
    }

    private static void startPreflight(Activity act, UiKit.Palette p, Instance inst,
                                       TemplateLogic.TemplateSpec template, Map<String, String> sourceIdMap,
                                       boolean isNewInstance, boolean settingsApplied, Consumer<Boolean> done) {
        Context app = act.getApplicationContext();
        String nixSystem = NixStoreRepo.currentSystem();
        TemplateLogic.SystemFilterResult sysRes = TemplateLogic.filterPackagesForSystem(template.packages, nixSystem);

        Distro.CancelToken cancel = new Distro.CancelToken();
        UiKit.ProgressDialog pd = UiKit.styledProgressDialog(act, p, I18n.t(S.tapply_preflight_title),
            I18n.t(S.tapply_preflight_checking), () -> {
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
                            int skipN = sysRes.skippedUnsupported.size();
                            String msg = skipN == 0 ? I18n.t(S.tapply_all_installed)
                                : I18n.p(S.tapply_all_installed_skipped_one, S.tapply_all_installed_skipped_other, skipN, skipN);
                            Toast.makeText(act, msg, Toast.LENGTH_LONG).show();
                            done.accept(settingsApplied);
                        }
                    });
                    return;
                }

                Distro.syncRuntimeConfig(app, inst);

                List<NixStoreLogic.SourceSpec> allSources = NixStoreRepo.allSources(app);
                Map<String, NixStoreLogic.SourceSpec> sourceById = new HashMap<>();
                for (NixStoreLogic.SourceSpec s : allSources) sourceById.put(s.id, s);
                Map<String, NixStoreLogic.SourceState> fetchedSources = new HashMap<>();
                Map<String, String> sourceFetchErrs = new HashMap<>();

                List<PreflightItem> items = new ArrayList<>();
                int total = missRes.missing.size();
                for (int i = 0; i < total; i++) {
                    cancel.check();
                    TemplateLogic.TemplatePkg pkg = missRes.missing.get(i);
                    int idx = i + 1;
                    int pct = Math.max(5, (i * 100) / total);
                    Consumer<String> onStepLine = line -> act.runOnUiThread(() -> {
                        if (!act.isFinishing() && !act.isDestroyed() && pd.isShowing()) {
                            pd.update(I18n.t(S.tapply_preflight_step_line, idx, total, pkg.attr, line), pct);
                        }
                    });
                    act.runOnUiThread(() -> {
                        if (!act.isFinishing() && !act.isDestroyed() && pd.isShowing()) {
                            pd.update(I18n.t(S.tapply_preflight_step, idx, total, pkg.attr), pct);
                        }
                    });

                    String effSid = sourceIdMap.getOrDefault(pkg.sourceId, pkg.sourceId);
                    NixStoreLogic.SourceSpec spec = sourceById.get(effSid);
                    if (spec == null) {
                        items.add(new PreflightItem(pkg, null, null, null, false, STATUS_ERROR,
                            I18n.t(S.tapply_err_source_not_found, effSid)));
                        continue;
                    }
                    String prevFetchErr = sourceFetchErrs.get(spec.id);
                    if (prevFetchErr != null) {
                        items.add(new PreflightItem(pkg, spec, null, null, false, STATUS_ERROR, prevFetchErr));
                        continue;
                    }

                    NixStoreLogic.SourceState src = null;
                    try {
                        src = fetchedSources.get(spec.id);
                        if (src == null) {
                            if (NixStoreLogic.isBuiltinLocalSource(spec)) {
                                src = NixStoreRepo.loadSource(app, spec.id);
                            } else if (spec.isFlake()) {
                                try {
                                    src = NixStoreRepo.ensureFlakeSourceFetched(app, inst, spec, cancel, onStepLine);
                                } catch (Distro.CancelledException ce) {
                                    throw ce;
                                } catch (Throwable fetchErr) {
                                    String errMsg = fetchErr.getMessage() != null ? fetchErr.getMessage() : fetchErr.toString();
                                    sourceFetchErrs.put(spec.id, errMsg);
                                    items.add(new PreflightItem(pkg, spec, null, null, false, STATUS_ERROR, errMsg));
                                    continue;
                                }
                            } else {
                                src = NixStoreRepo.loadSource(app, spec.id);
                            }
                            fetchedSources.put(spec.id, src);
                        }
                        String flakeRef = NixStoreRepo.resolveFlakeRef(app, spec, src);
                        if (flakeRef.isEmpty()) {
                            items.add(new PreflightItem(pkg, spec, src, null, false, STATUS_ERROR,
                                I18n.t(S.tapply_err_source_unfetched, spec.name)));
                            continue;
                        }

                        NixStoreLogic.DryRunPlan plan = NixStoreRepo.probePackage(
                            app, inst, spec, src, flakeRef, pkg.attr, pkg.allowUnfree, cancel, onStepLine);
                        boolean needsUnfree = plan.unfreeBlocked || pkg.allowUnfree;
                        if (plan.unfreeBlocked && !pkg.allowUnfree) {
                            plan = NixStoreRepo.probePackage(
                                app, inst, spec, src, flakeRef, pkg.attr, true, cancel, onStepLine);
                        }
                        if (!plan.error.isEmpty()) {
                            items.add(new PreflightItem(pkg, spec, src, plan, needsUnfree, STATUS_ERROR, plan.error));
                        } else if (plan.truncated) {
                            int bn = Math.max(plan.declaredBuildCount, Math.max(1, plan.toBuild.size()));
                            items.add(new PreflightItem(pkg, spec, src, plan, needsUnfree, STATUS_NEEDS_BUILD,
                                I18n.p(S.tapply_needs_build_one, S.tapply_needs_build_other, bn, bn)));
                        } else if (!plan.toBuild.isEmpty()) {
                            int bn = plan.toBuild.size();
                            boolean flakeVerified = NixStoreLogic.isBuiltinLocalSource(spec)
                                && Distro.isBundledFlakeUntouched(app, inst);
                            if (TemplateLogic.canBuildLocalGlue(pkg, spec, plan, flakeVerified)) {
                                int fn = plan.toFetch.size();
                                String sz = fn == 0 ? I18n.t(S.tapply_in_shared_store_nodl)
                                    : (plan.fetchSummary.isEmpty()
                                        ? I18n.p(S.tapply_fetch_items_one, S.tapply_fetch_items_other, fn, fn)
                                        : plan.fetchSummary);
                                String note = I18n.p(S.tapply_local_glue_note_one, S.tapply_local_glue_note_other, bn, bn, sz);
                                items.add(new PreflightItem(pkg, spec, src, plan, needsUnfree, true,
                                    needsUnfree ? STATUS_UNFREE : STATUS_READY,
                                    needsUnfree ? I18n.t(S.tapply_unfree_note, note) : note));
                            } else {
                                items.add(new PreflightItem(pkg, spec, src, plan, needsUnfree, STATUS_NEEDS_BUILD,
                                    I18n.p(S.tapply_needs_build_one, S.tapply_needs_build_other, bn, bn)));
                            }
                        } else if (!plan.isCacheHit()) {
                            items.add(new PreflightItem(pkg, spec, src, plan, needsUnfree, STATUS_ERROR,
                                I18n.t(S.tapply_unknown_error)));
                        } else if (needsUnfree) {
                            int fn = plan.toFetch.size();
                            String sz = plan.isAlreadyInStore() ? I18n.t(S.tapply_in_shared_store)
                                : (plan.fetchSummary.isEmpty() ? I18n.p(S.tapply_fetch_items_one, S.tapply_fetch_items_other, fn, fn) : plan.fetchSummary);
                            items.add(new PreflightItem(pkg, spec, src, plan, true, STATUS_UNFREE,
                                I18n.t(S.tapply_unfree_note, sz)));
                        } else {
                            int fn = plan.toFetch.size();
                            String sz = plan.isAlreadyInStore() ? I18n.t(S.tapply_in_shared_store_nodl)
                                : I18n.t(S.tapply_cache_hit_note, plan.fetchSummary.isEmpty()
                                    ? I18n.p(S.tapply_fetch_items_one, S.tapply_fetch_items_other, fn, fn) : plan.fetchSummary);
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
                        Toast.makeText(act, I18n.t(S.tapply_preflight_cancelled), Toast.LENGTH_SHORT).show();
                        done.accept(settingsApplied);
                    }
                });
            } catch (Throwable t) {
                act.runOnUiThread(() -> {
                    pd.dismiss();
                    if (!act.isFinishing() && !act.isDestroyed()) {
                        ReliabilityUi.showOperationErrorDialog(act, p, I18n.t(S.tapply_preflight_failed),
                            t, () -> done.accept(settingsApplied));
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
        meta.append(I18n.t(S.tapply_meta_line, template.name, inst.name));
        meta.append('\n').append(I18n.t(S.tapply_meta_ready, readyCnt));
        if (unfreeCnt > 0) meta.append(I18n.t(S.tapply_meta_unfree, unfreeCnt));
        if (!alreadyInstalled.isEmpty()) meta.append(I18n.t(S.tapply_meta_installed, alreadyInstalled.size()));
        if (!archSkipped.isEmpty()) meta.append(I18n.t(S.tapply_meta_arch, archSkipped.size()));
        if (skipCnt > 0) meta.append(I18n.t(S.tapply_meta_skip, skipCnt));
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
                pillLbl = I18n.t(S.tapply_pill_ready); pillBg = p.greenPill; pillFg = p.greenPillText;
            } else if (it.status == STATUS_UNFREE) {
                pillLbl = "unfree"; pillBg = p.accentSoft; pillFg = p.accentText;
            } else if (it.status == STATUS_NEEDS_BUILD) {
                pillLbl = I18n.t(S.tapply_pill_needs_build); pillBg = p.dangerSoft; pillFg = p.danger;
            } else {
                pillLbl = I18n.t(S.tapply_pill_skip); pillBg = p.dangerSoft; pillFg = p.danger;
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
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < archSkipped.size(); i++) {
                if (i > 0) sb.append(", ");
                sb.append(archSkipped.get(i).attr);
            }
            TextView archTv = UiKit.text(act, I18n.t(S.tapply_arch_skipped_list, NixStoreRepo.currentSystem(), sb.toString()),
                12f, p.textTertiary, UiKit.SANS);
            archTv.setPadding(dp(act, 2), dp(act, 8), dp(act, 2), 0);
            body.addView(archTv);
        }

        final CheckBox unfreeCb;
        if (unfreeCnt > 0) {
            unfreeCb = new CheckBox(act);
            unfreeCb.setText(I18n.p(S.tapply_allow_unfree_cb_one, S.tapply_allow_unfree_cb_other, unfreeCnt, unfreeCnt));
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
            mergeSettingsCb.setText(I18n.t(S.tapply_merge_settings_cb, describePortableSettings(template)));
            mergeSettingsCb.setTextColor(p.textPrimary);
            mergeSettingsCb.setTextSize(13f);
            mergeSettingsCb.setChecked(true);
            body.addView(mergeSettingsCb, UiKit.lpMatchWrap(act, 8, 0));
        } else {
            mergeSettingsCb = null;
        }

        TextView guardNote = UiKit.text(act, I18n.t(S.tapply_guard_note),
            11.5f, p.textTertiary, UiKit.SANS);
        guardNote.setPadding(dp(act, 2), dp(act, 8), dp(act, 2), 0);
        body.addView(guardNote);

        ScrollView sv = UiKit.cappedScrollView(act, 0.56f);
        sv.addView(body);

        UiKit.StyledDialog sd = UiKit.styledDialog(act, p, I18n.t(S.tapply_confirm_title), sv);
        sd.dialog.setCancelable(false);
        sd.addAction(I18n.t(isNewInstance ? S.tapply_install_later : S.common_cancel), p.surfaceMuted, p.textSecondary, p.surfacePressed, () -> {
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
                tv.setText(I18n.t(S.tapply_start_install_n, n));
                btn.setEnabled(true);
                btn.setAlpha(1f);
            } else if (applySet) {
                tv.setText(I18n.t(S.tapply_merge_only_btn));
                btn.setEnabled(true);
                btn.setAlpha(1f);
            } else {
                tv.setText(I18n.t(S.tapply_nothing_installable));
                btn.setEnabled(false);
                btn.setAlpha(0.5f);
            }
        };

        installBtnRef[0] = sd.addAction(I18n.t(S.tapply_start_install), p.accentSoft, p.accentText, p.accentPressed, () -> {
            boolean allowUnfree = unfreeCb != null && unfreeCb.isChecked();
            boolean applySet = mergeSettingsCb != null && mergeSettingsCb.isChecked();
            List<PreflightItem> toInstall = new ArrayList<>();
            List<String> skipped = new ArrayList<>();
            for (TemplateLogic.TemplatePkg a : alreadyInstalled) skipped.add(I18n.t(S.tapply_skip_installed, a.attr));
            for (TemplateLogic.TemplatePkg a : archSkipped) skipped.add(I18n.t(S.tapply_skip_arch, a.attr));
            for (PreflightItem it : items) {
                if (it.status == STATUS_READY) toInstall.add(it);
                else if (it.status == STATUS_UNFREE) {
                    if (allowUnfree) toInstall.add(it);
                    else skipped.add(I18n.t(S.tapply_skip_unfree_unchecked, it.pkg.attr));
                } else {
                    skipped.add(I18n.t(S.tapply_skip_reason, it.pkg.attr, it.note));
                }
            }
            sd.dismiss();
            if (applySet) applyPortableSettings(act.getApplicationContext(), inst, template);
            if (toInstall.isEmpty()) {
                if (applySet) Toast.makeText(act, I18n.t(S.tapply_settings_merged), Toast.LENGTH_SHORT).show();
                done.accept(settingsApplied || applySet);
                return;
            }
            executeBatchInstall(act, p, inst, template.name, toInstall, new ArrayList<>(), skipped,
                settingsApplied || applySet, false, done);
        });
        if (unfreeCb != null) unfreeCb.setOnCheckedChangeListener((b, c) -> syncBtn.run());
        if (mergeSettingsCb != null) mergeSettingsCb.setOnCheckedChangeListener((b, c) -> syncBtn.run());
        syncBtn.run();
        sd.show();
    }

    /* ======================== BATCH INSTALL & RETRY ======================== */

    private static void executeBatchInstall(Activity act, UiKit.Palette p, Instance inst, String templateName,
                                            List<PreflightItem> queue, List<String> prevSucceeded,
                                            List<String> skipped, boolean settingsApplied,
                                            boolean reprobeBeforeInstall, Consumer<Boolean> done) {
        Context app = act.getApplicationContext();
        Distro.CancelToken cancel = new Distro.CancelToken();
        int qSize = queue.size();
        UiKit.ProgressDialog pd = UiKit.styledProgressDialog(act, p, I18n.t(S.tapply_applying_title),
            I18n.p(S.tapply_preparing_install_one, S.tapply_preparing_install_other, qSize, qSize), cancel::cancel);

        Thread worker = new Thread(() -> {
            List<String> succeeded = new ArrayList<>(prevSucceeded);
            List<FailedInstall> failed = new ArrayList<>();
            boolean cancelled = false;
            int total = queue.size();

            if (reprobeBeforeInstall) {
                Distro.syncRuntimeConfig(app, inst);
            }

            for (int i = 0; i < total; i++) {
                if (cancel.isCancelled()) {
                    cancelled = true;
                    for (int j = i; j < total; j++) {
                        failed.add(new FailedInstall(queue.get(j), I18n.t(S.tapply_cancelled_reason)));
                    }
                    break;
                }
                PreflightItem it = queue.get(i);
                int idx = i + 1;
                int basePct = (i * 100) / total;
                Consumer<String> onStepLine = line -> act.runOnUiThread(() -> {
                    if (!act.isFinishing() && !act.isDestroyed() && pd.isShowing()) {
                        pd.update(I18n.t(S.tapply_installing_step_line, idx, total, it.pkg.attr, line),
                            Math.max(5, basePct));
                    }
                });
                act.runOnUiThread(() -> {
                    if (!act.isFinishing() && !act.isDestroyed() && pd.isShowing()) {
                        pd.update(I18n.t(reprobeBeforeInstall ? S.tapply_preflight_step : S.tapply_installing_step,
                            idx, total, it.pkg.attr), Math.max(5, basePct));
                    }
                });
                try {
                    NixStoreLogic.SourceState effSrc = it.src;
                    NixStoreLogic.DryRunPlan effPlan = it.plan;
                    boolean effAllowLocal = it.allowLocalBuild;
                    String flakeRef = NixStoreRepo.resolveFlakeRef(app, it.spec, effSrc);

                    if (reprobeBeforeInstall) {
                        if (NixStoreLogic.isBuiltinLocalSource(it.spec)) {
                            effSrc = NixStoreRepo.loadSource(app, it.spec.id);
                            flakeRef = NixStoreRepo.resolveFlakeRef(app, it.spec, effSrc);
                        }
                        effPlan = NixStoreRepo.probePackage(
                            app, inst, it.spec, effSrc, flakeRef, it.pkg.attr, it.requiresUnfreeConsent, cancel, onStepLine);
                        if (!effPlan.error.isEmpty()) {
                            failed.add(new FailedInstall(it, effPlan.error));
                            continue;
                        }
                        if (effPlan.unfreeBlocked) {
                            failed.add(new FailedInstall(it, I18n.t(S.tapply_skip_unfree_unchecked, it.pkg.attr)));
                            continue;
                        }
                        if (effPlan.truncated) {
                            int bn = Math.max(effPlan.declaredBuildCount, Math.max(1, effPlan.toBuild.size()));
                            failed.add(new FailedInstall(it,
                                I18n.p(S.tapply_needs_build_one, S.tapply_needs_build_other, bn, bn)));
                            continue;
                        }
                        if (!effPlan.toBuild.isEmpty()) {
                            boolean flakeVerified = NixStoreLogic.isBuiltinLocalSource(it.spec)
                                && Distro.isBundledFlakeUntouched(app, inst);
                            if (TemplateLogic.canBuildLocalGlue(it.pkg, it.spec, effPlan, flakeVerified)) {
                                effAllowLocal = true;
                            } else {
                                int bn = effPlan.toBuild.size();
                                failed.add(new FailedInstall(it,
                                    I18n.p(S.tapply_needs_build_one, S.tapply_needs_build_other, bn, bn)));
                                continue;
                            }
                        } else if (effPlan.isCacheHit()) {
                            effAllowLocal = false;
                        } else {
                            failed.add(new FailedInstall(it, I18n.t(S.tapply_unknown_error)));
                            continue;
                        }
                        act.runOnUiThread(() -> {
                            if (!act.isFinishing() && !act.isDestroyed() && pd.isShowing()) {
                                pd.update(I18n.t(S.tapply_installing_step, idx, total, it.pkg.attr),
                                    Math.max(5, basePct));
                            }
                        });
                    }

                    boolean primaryOnly = effPlan != null && !effPlan.usedFallback;
                    boolean allowFallback = effPlan != null && !effPlan.skippedCaches.isEmpty();
                    List<String> preFetch = (effAllowLocal && effPlan != null) ? effPlan.toFetch : null;
                    NixStoreRepo.installPackage(
                        app, inst, it.spec, effSrc, flakeRef, it.pkg.attr, "",
                        effAllowLocal /* strict --max-jobs 0 except verified built-in local glue */,
                        effAllowLocal /* two-phase: pre-realize toFetch with --max-jobs 0, then build glue --offline */,
                        preFetch,
                        it.requiresUnfreeConsent,
                        primaryOnly, allowFallback, cancel, onStepLine);
                    succeeded.add(it.pkg.attr);
                } catch (Distro.CancelledException ce) {
                    cancelled = true;
                    for (int j = i; j < total; j++) {
                        failed.add(new FailedInstall(queue.get(j), I18n.t(S.tapply_cancelled_reason)));
                    }
                    break;
                } catch (Throwable t) {
                    String err = t.getMessage() != null ? t.getMessage() : t.toString();
                    Distro.GuestCommandException gce = ReliabilityUi.findGuestCommandException(t);
                    ReliabilityMonitor.Incident sigInc = null;
                    if (gce != null && gce.exitCode == 137) {
                        sigInc = gce.incident != null ? gce.incident : ReliabilityMonitor.findRecentIncident(inst.id, 30_000L);
                    }
                    failed.add(new FailedInstall(it, err, sigInc));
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

        String header = I18n.t(cancelled ? S.tapply_summary_cancelled
                : (failed.isEmpty() ? S.tapply_summary_done : S.tapply_summary_partial))
            + "\n" + I18n.t(S.tapply_summary_ok, succeeded.size())
            + (skipped.isEmpty() ? "" : I18n.t(S.tapply_summary_skipped, skipped.size()))
            + (failed.isEmpty() ? "" : I18n.t(S.tapply_summary_failed, failed.size()));
        TextView htv = UiKit.text(act, header, 13.5f, p.textSecondary, UiKit.SANS);
        htv.setLineSpacing(dp(act, 2), 1f);
        body.addView(htv);

        if (!succeeded.isEmpty()) {
            addSummaryBlock(act, p, body, I18n.t(S.tapply_block_installed, succeeded.size()), succeeded, p.greenPillText);
        }
        if (!failed.isEmpty()) {
            List<String> flines = new ArrayList<>(failed.size());
            for (FailedInstall f : failed) flines.add(f.item.pkg.attr + " — " + f.error);
            addSummaryBlock(act, p, body, I18n.t(S.tapply_block_failed, failed.size()), flines, p.danger);
        }
        if (!skipped.isEmpty()) {
            addSummaryBlock(act, p, body, I18n.t(S.tapply_block_skipped, skipped.size()), skipped, p.textSecondary);
        }

        ScrollView sv = UiKit.cappedScrollView(act, 0.55f);
        sv.addView(body);

        UiKit.StyledDialog sd = UiKit.styledDialog(act, p, templateName, sv);
        sd.dialog.setCancelable(false);
        ReliabilityMonitor.Incident firstSigkill = null;
        for (FailedInstall f : failed) {
            if (f.sigkillIncident != null) { firstSigkill = f.sigkillIncident; break; }
        }
        if (firstSigkill != null) {
            final ReliabilityMonitor.Incident incRef = firstSigkill;
            sd.addAction(I18n.t(S.rel_btn_diagnose_fix), p.dangerSoft, p.danger, p.surfacePressed, () -> {
                ReliabilityUi.showSigkillDialog(act, p, incRef);
            });
        }
        if (!failed.isEmpty()) {
            sd.addAction(I18n.t(S.tapply_retry_failed), p.surfaceMuted, p.accentText, p.surfacePressed, () -> {
                sd.dismiss();
                List<PreflightItem> retryQueue = new ArrayList<>(failed.size());
                for (FailedInstall f : failed) retryQueue.add(f.item);
                executeBatchInstall(act, p, inst, templateName, retryQueue, succeeded, skipped,
                    settingsApplied, true /* re-run preflight on Retry */, done);
            });
        }
        sd.addAction(I18n.t(S.tapply_done_btn), p.accentSoft, p.accentText, p.accentPressed, () -> {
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
