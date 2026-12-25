package today.honkai.oronix.template;

import android.app.Activity;
import android.content.Context;
import android.graphics.Typeface;
import android.os.Looper;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import today.honkai.oronix.I18n;
import today.honkai.oronix.S;
import today.honkai.oronix.WaylandServer;
import today.honkai.oronix.core.GuestCommandRunner;
import today.honkai.oronix.core.GuestConfigLogic;
import today.honkai.oronix.core.GuestPathResolver;
import today.honkai.oronix.core.HttpClient;
import today.honkai.oronix.core.MirrorLogic;
import today.honkai.oronix.core.PrefsStore;
import today.honkai.oronix.display.ViewportLayoutLogic;
import today.honkai.oronix.distro.AppCatalog;
import today.honkai.oronix.distro.FlakeAssetSync;
import today.honkai.oronix.distro.Instance;
import today.honkai.oronix.distro.InstanceStore;
import today.honkai.oronix.platform.ReliabilityMonitor;
import today.honkai.oronix.platform.ReliabilityUi;
import today.honkai.oronix.store.NixStoreLogic;
import today.honkai.oronix.store.NixStoreRepo;
import today.honkai.oronix.ui.UiKit;

/**
 * Applies an official or third-party preset to a newly created or existing Nix instance:
 * 0. Mandatory Security Review dialog for non-official presets (opt-in default-unchecked customApps/extraEnv/extraArgs).
 * 1. One-tap re-enable prompt if a linked built-in binary cache (e.g. Honkai Cachix) is disabled.
 * 2. Portable instance settings / appOverrides / customApps merge (incremental, never uninstalling packages).
 * 3. System filtering, dry-run preflight (with verified Oronix glue local build for official presets only & unfree consent),
 *    two-phase installation with progress, and summary dialog with one-tap retry & SIGKILL diagnostics.
 */
public final class TemplateApplyHelper {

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
        final boolean greenLightEligible;

        PreflightItem(TemplateLogic.TemplatePkg pkg, NixStoreLogic.SourceSpec spec,
                      NixStoreLogic.SourceState src, NixStoreLogic.DryRunPlan plan,
                      boolean requiresUnfreeConsent, boolean allowLocalBuild, int status, String note,
                      boolean greenLightEligible) {
            this.pkg = pkg;
            this.spec = spec;
            this.src = src;
            this.plan = plan;
            this.requiresUnfreeConsent = requiresUnfreeConsent;
            this.allowLocalBuild = allowLocalBuild;
            this.status = status;
            this.note = note != null ? note : "";
            this.greenLightEligible = greenLightEligible;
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

    private TemplateApplyHelper() {}

    public static void apply(Activity act, UiKit.Palette p, Instance inst,
                      TemplateLogic.TemplateSpec template, boolean isNewInstance,
                      Runnable onFinished) {
        applyWithResult(act, p, inst, template, isNewInstance,
            onFinished != null ? (applied -> onFinished.run()) : null);
    }

    public static void applyWithResult(Activity act, UiKit.Palette p, Instance inst,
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
        if (!template.official) {
            showThirdPartySecurityReviewDialog(act, p, inst, template, isNewInstance, done);
            return;
        }
        stepCheckLinkedCaches(act, p, inst, template, isNewInstance, done);
    }

    /**
     * Applies a template spec whose sensitive items have already been reviewed and filtered by an
     * upstream preview dialog (e.g. {@link ConfigTransferHelper} portable JSON import). Skips Step 0
     * to avoid duplicate prompts while still honoring {@code template.official == false} (no
     * green-light auto-install; always shows package preflight confirmation).
     */
    static void applyPreReviewed(Activity act, UiKit.Palette p, Instance inst,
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
        stepCheckLinkedCaches(act, p, inst, template, isNewInstance, done);
    }

    /* ======================== STEP 0: MANDATORY THIRD-PARTY SECURITY REVIEW ======================== */

    private static void showThirdPartySecurityReviewDialog(Activity act, UiKit.Palette p, Instance inst,
                                                           TemplateLogic.TemplateSpec template,
                                                           boolean isNewInstance,
                                                           Consumer<Boolean> done) {
        int amberBg = p.dark ? 0xFF3B2A12 : 0xFFFEF3C7;
        int amberFg = p.dark ? 0xFFFBBF24 : 0xFFB45309;
        String srcName = (template.sourceName != null && !template.sourceName.isEmpty())
            ? template.sourceName : template.sourceId;

        LinearLayout body = new LinearLayout(act);
        body.setOrientation(LinearLayout.VERTICAL);

        LinearLayout badgeRow = UiKit.buttonRow(act);
        badgeRow.addView(UiKit.pill(act, I18n.t(S.tpl_badge_third_party_source, srcName),
            amberBg, amberFg, 0, 22, 11f, 999f));
        body.addView(badgeRow);

        TextView warnBox = UiKit.text(act, I18n.t(S.tapply_tp_warning_banner), 12.5f, amberFg, UiKit.SANS_MED);
        warnBox.setLineSpacing(dp(act, 2), 1f);
        warnBox.setBackground(UiKit.roundRect(act, amberBg, 12f));
        warnBox.setPadding(dp(act, 12), dp(act, 10), dp(act, 12), dp(act, 10));
        body.addView(warnBox, UiKit.lpMatchWrap(act, 10, 0));

        TextView metaTv = UiKit.text(act, I18n.t(S.tapply_meta_line, template.name, inst.name),
            13f, p.textSecondary, UiKit.SANS);
        metaTv.setPadding(dp(act, 2), dp(act, 10), dp(act, 2), 0);
        body.addView(metaTv);

        /* Package summary */
        if (!template.packages.isEmpty()) {
            StringBuilder pkgSb = new StringBuilder();
            for (int i = 0; i < template.packages.size(); i++) {
                TemplateLogic.TemplatePkg pkg = template.packages.get(i);
                if (i > 0) pkgSb.append('\n');
                pkgSb.append("• ").append(pkg.sourceId).append('#').append(pkg.attr);
                if (pkg.allowUnfree) pkgSb.append(" [unfree]");
                if (!NixStoreLogic.isBuiltinSourceId(pkg.sourceId)) {
                    pkgSb.append(" [").append(I18n.t(S.tapply_tp_custom_source_tag)).append(']');
                }
            }
            addReviewCodeBlock(act, p, body, I18n.t(S.tapply_tp_sec_packages, template.packages.size()),
                pkgSb.toString(), p.textPrimary);
        } else {
            TextView noPkgTv = UiKit.text(act, I18n.t(S.tpl_no_extra_pkgs), 12.5f, p.textTertiary, UiKit.SANS);
            noPkgTv.setPadding(dp(act, 2), dp(act, 6), dp(act, 2), 0);
            body.addView(noPkgTv);
        }

        /* Safe portable base & non-env/non-args settings summary */
        TemplateLogic.TemplateSpec safeOnly = TemplateLogic.copySpecWithOptions(template, false, false);
        String safeDesc = safeOnly != null ? describePortableSettings(safeOnly, true, true) : "";
        if (!safeDesc.isEmpty()) {
            addReviewTextBlock(act, p, body, I18n.t(S.tapply_tp_sec_base_settings), safeDesc, p.textSecondary);
        }

        TemplateSourceLogic.PresetRiskSummary risk = TemplateSourceLogic.inspectRisks(template);

        if (risk.hasStrippedDangerousEnvKeys()) {
            String blockedText = I18n.t(S.tapply_tp_blocked_env_notice,
                String.join(", ", risk.strippedDangerousEnvKeys));
            TextView blkTv = UiKit.text(act, blockedText, 12f, p.danger, UiKit.SANS_MED);
            blkTv.setLineSpacing(dp(act, 2), 1f);
            blkTv.setBackground(UiKit.roundRect(act, p.dangerSoft, 10f));
            blkTv.setPadding(dp(act, 10), dp(act, 8), dp(act, 10), dp(act, 8));
            body.addView(blkTv, UiKit.lpMatchWrap(act, 10, 0));
        }

        if (risk.hasUnfreePackages()) {
            addReviewTextBlock(act, p, body, I18n.t(S.tapply_tp_sec_unfree),
                I18n.t(S.tapply_tp_unfree_note, String.join(", ", risk.unfreePackages)), amberFg);
        }

        if (risk.hasCustomSourcePackages()) {
            addReviewTextBlock(act, p, body, I18n.t(S.tapply_tp_sec_custom_sources),
                I18n.t(S.tapply_tp_custom_sources_note, String.join(", ", risk.customSourcePackages)), amberFg);
        }

        final CheckBox customAppsCb;
        if (risk.hasCustomApps()) {
            StringBuilder caSb = new StringBuilder();
            for (int i = 0; i < risk.customApps.size(); i++) {
                TemplateSourceLogic.CustomAppRisk ca = risk.customApps.get(i);
                if (i > 0) caSb.append('\n');
                caSb.append("• ").append(ca.name);
                if (ca.terminal) caSb.append(" [terminal]");
                caSb.append("\n  $ ").append(ca.exec);
                if (!ca.workDir.isEmpty()) caSb.append("\n  cwd: ").append(ca.workDir);
            }
            addReviewCodeBlock(act, p, body, I18n.t(S.tapply_tp_sec_custom_apps, risk.customApps.size()),
                caSb.toString(), p.textPrimary);

            customAppsCb = new CheckBox(act);
            int caCount = risk.customApps.size();
            customAppsCb.setText(I18n.p(S.tapply_tp_cb_custom_apps_one, S.tapply_tp_cb_custom_apps_other,
                caCount, caCount));
            customAppsCb.setTextColor(p.textPrimary);
            customAppsCb.setTextSize(13f);
            customAppsCb.setChecked(false);
            body.addView(customAppsCb, UiKit.lpMatchWrap(act, 6, 0));
        } else {
            customAppsCb = null;
        }

        final CheckBox envArgsCb;
        if (risk.hasExtraEnvOrArgs()) {
            StringBuilder eaSb = new StringBuilder();
            for (String line : risk.extraEnvLines) {
                if (eaSb.length() > 0) eaSb.append('\n');
                eaSb.append("env: ").append(line);
            }
            for (String entry : risk.extraArgsEntries) {
                if (eaSb.length() > 0) eaSb.append('\n');
                eaSb.append("args: ").append(entry);
            }
            addReviewCodeBlock(act, p, body, I18n.t(S.tapply_tp_sec_env_args), eaSb.toString(), p.textPrimary);

            envArgsCb = new CheckBox(act);
            envArgsCb.setText(I18n.t(S.tapply_tp_cb_env_args));
            envArgsCb.setTextColor(p.textPrimary);
            envArgsCb.setTextSize(13f);
            envArgsCb.setChecked(false);
            body.addView(envArgsCb, UiKit.lpMatchWrap(act, 6, 0));
        } else {
            envArgsCb = null;
        }

        ScrollView sv = UiKit.cappedScrollView(act, 0.58f);
        sv.addView(body);

        UiKit.StyledDialog sd = UiKit.styledDialog(act, p, I18n.t(S.tapply_tp_review_title), sv);
        sd.dialog.setCancelable(false);
        sd.addAction(I18n.t(isNewInstance ? S.tapply_skip_template : S.common_cancel),
            p.surfaceMuted, p.textSecondary, p.surfacePressed, () -> {
                sd.dismiss();
                done.accept(false);
            });

        final LinearLayout[] continueBtnRef = { null };
        Runnable syncContinue = () -> {
            boolean incApps = customAppsCb != null && customAppsCb.isChecked();
            boolean incEnvArgs = envArgsCb != null && envArgsCb.isChecked();
            TemplateLogic.TemplateSpec preview = TemplateLogic.copySpecWithOptions(template, incApps, incEnvArgs);
            boolean canProceed = preview != null && preview.hasAnythingToApply();
            LinearLayout btn = continueBtnRef[0];
            if (btn == null) return;
            TextView tv = (TextView) btn.getChildAt(btn.getChildCount() - 1);
            tv.setText(I18n.t(canProceed ? S.tapply_tp_continue_btn : S.tapply_tp_nothing_selected));
            btn.setEnabled(canProceed);
            btn.setAlpha(canProceed ? 1f : 0.5f);
        };

        continueBtnRef[0] = sd.addAction(I18n.t(S.tapply_tp_continue_btn),
            p.accentSoft, p.accentText, p.accentPressed, () -> {
                boolean incApps = customAppsCb != null && customAppsCb.isChecked();
                boolean incEnvArgs = envArgsCb != null && envArgsCb.isChecked();
                TemplateLogic.TemplateSpec approved = TemplateLogic.copySpecWithOptions(template, incApps, incEnvArgs);
                if (approved == null || !approved.hasAnythingToApply()) return;
                sd.dismiss();
                stepCheckLinkedCaches(act, p, inst, approved, isNewInstance, done);
            });
        if (customAppsCb != null) customAppsCb.setOnCheckedChangeListener((b, c) -> syncContinue.run());
        if (envArgsCb != null) envArgsCb.setOnCheckedChangeListener((b, c) -> syncContinue.run());
        syncContinue.run();
        sd.show();
    }

    private static void addReviewCodeBlock(Activity act, UiKit.Palette p, LinearLayout parent,
                                           String title, String content, int textColor) {
        TextView hdr = UiKit.text(act, title, 12.5f, p.textPrimary, UiKit.SANS_BOLD);
        hdr.setPadding(dp(act, 2), dp(act, 12), dp(act, 2), dp(act, 4));
        parent.addView(hdr);
        TextView tv = UiKit.text(act, content, 12f, textColor, Typeface.MONOSPACE);
        tv.setBackground(UiKit.roundRect(act, p.bg, 10f));
        tv.setPadding(dp(act, 10), dp(act, 8), dp(act, 10), dp(act, 8));
        parent.addView(tv, UiKit.lpMatchWrap(act, 0, 0));
    }

    private static void addReviewTextBlock(Activity act, UiKit.Palette p, LinearLayout parent,
                                           String title, String content, int textColor) {
        TextView hdr = UiKit.text(act, title, 12.5f, p.textPrimary, UiKit.SANS_BOLD);
        hdr.setPadding(dp(act, 2), dp(act, 10), dp(act, 2), dp(act, 4));
        parent.addView(hdr);
        TextView tv = UiKit.text(act, content, 12.5f, textColor, UiKit.SANS);
        tv.setLineSpacing(dp(act, 2), 1f);
        tv.setBackground(UiKit.roundRect(act, p.bg, 10f));
        tv.setPadding(dp(act, 10), dp(act, 8), dp(act, 10), dp(act, 8));
        parent.addView(tv, UiKit.lpMatchWrap(act, 0, 0));
    }

    /* ======================== STEP 1: BUILT-IN LINKED CACHE CHECK ======================== */

    private static void stepCheckLinkedCaches(Activity act, UiKit.Palette p, Instance inst,
                                              TemplateLogic.TemplateSpec template, boolean isNewInstance,
                                              Consumer<Boolean> done) {
        Context app = act.getApplicationContext();
        List<MirrorLogic.ExtraCacheSpec> disabled = TemplateLogic.collectDisabledLinkedCaches(
            template, NixStoreRepo.currentSystem(), NixStoreRepo.allSources(app), PrefsStore.getExtraCaches(app));
        if (disabled.isEmpty()) {
            stepAfterCacheCheck(act, p, inst, template, isNewInstance, done);
            return;
        }

        LinearLayout body = new LinearLayout(act);
        body.setOrientation(LinearLayout.VERTICAL);
        TextView msg = UiKit.text(act,
            I18n.t(template.official ? S.tapply_enable_cache_msg : S.tapply_enable_cache_msg_tp),
            13.5f, p.textSecondary, UiKit.SANS);
        msg.setLineSpacing(dp(act, 2), 1f);
        body.addView(msg);

        for (MirrorLogic.ExtraCacheSpec cache : disabled) {
            LinearLayout box = new LinearLayout(act);
            box.setOrientation(LinearLayout.VERTICAL);
            box.setBackground(UiKit.roundRect(act, p.bg, 12f));
            box.setPadding(dp(act, 12), dp(act, 10), dp(act, 12), dp(act, 10));
            box.addView(UiKit.text(act, cache.displayName(), 13.5f, p.textPrimary, UiKit.SANS_MED));
            TextView urlTv = UiKit.text(act, cache.url, 12f, p.textSecondary, Typeface.MONOSPACE);
            urlTv.setPadding(0, dp(act, 3), 0, 0);
            box.addView(urlTv);
            body.addView(box, UiKit.lpMatchWrap(act, 10, 0));
        }

        UiKit.StyledDialog sd = UiKit.styledDialog(act, p, I18n.t(S.tapply_enable_cache_title), body);
        sd.dialog.setCancelable(false);
        sd.addAction(I18n.t(isNewInstance ? S.tapply_skip_template : S.common_cancel),
            p.surfaceMuted, p.textSecondary, p.surfacePressed, () -> {
                sd.dismiss();
                done.accept(false);
            });
        sd.addAction(I18n.t(S.tapply_enable_cache_btn), p.accentSoft, p.accentText, p.accentPressed, () -> {
            sd.dismiss();
            reenableCaches(app, disabled);
            if (PrefsStore.isSyncMirrorsEnabled(app)) FlakeAssetSync.syncAllInstalledAsync(app);
            else FlakeAssetSync.syncRuntimeConfigAsync(app, inst);
            stepAfterCacheCheck(act, p, inst, template, isNewInstance, done);
        });
        sd.show();
    }

    private static void reenableCaches(Context app, List<MirrorLogic.ExtraCacheSpec> disabled) {
        Set<String> targetIds = new HashSet<>();
        for (MirrorLogic.ExtraCacheSpec c : disabled) targetIds.add(c.id);
        List<MirrorLogic.ExtraCacheSpec> list = PrefsStore.getExtraCaches(app);
        boolean changed = false;
        for (int i = 0; i < list.size(); i++) {
            MirrorLogic.ExtraCacheSpec c = list.get(i);
            if (targetIds.contains(c.id) && !c.enabled) {
                list.set(i, new MirrorLogic.ExtraCacheSpec(
                    c.id, c.name, c.url, c.publicKey, c.priority, true, c.builtin));
                changed = true;
            }
        }
        if (changed) PrefsStore.saveExtraCaches(app, list);
    }

    /* ======================== STEP 2: PORTABLE SETTINGS MERGE ======================== */

    private static void stepAfterCacheCheck(Activity act, UiKit.Palette p, Instance inst,
                                            TemplateLogic.TemplateSpec template, boolean isNewInstance,
                                            Consumer<Boolean> done) {
        Context app = act.getApplicationContext();
        if (template.packages.isEmpty()) {
            if (isNewInstance) {
                boolean applyBase = template.hasBaseInstanceSettings();
                boolean applyApps = TemplateLogic.shouldApplyAppCustomizationsImmediately(template, true);
                boolean applied = (applyBase || applyApps)
                    && applySettings(app, inst, template, applyBase, applyApps);
                done.accept(applied);
            } else if (template.hasPortableSettings()) {
                confirmAndApplySettingsOnly(act, p, inst, template,
                    template.hasBaseInstanceSettings(), template.hasAppCustomizations(), done);
            } else {
                done.accept(false);
            }
            return;
        }
        boolean settingsApplied = false;
        if (isNewInstance && template.hasBaseInstanceSettings()) {
            settingsApplied = applyBaseInstanceSettings(app, inst, template);
        }
        startPreflight(act, p, inst, template, isNewInstance, settingsApplied, done);
    }

    private static void confirmAndApplySettingsOnly(Activity act, UiKit.Palette p, Instance inst,
                                                    TemplateLogic.TemplateSpec template,
                                                    boolean applyBase, boolean applyApps,
                                                    Consumer<Boolean> done) {
        TextView tv = UiKit.text(act,
            I18n.t(S.tapply_settings_only_msg, describePortableSettings(template, applyBase, applyApps)),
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
            boolean changed = applySettings(act.getApplicationContext(), inst, template, applyBase, applyApps);
            if (changed) Toast.makeText(act, I18n.t(S.tapply_settings_merged), Toast.LENGTH_SHORT).show();
            done.accept(changed);
        });
        sd.show();
    }

    static void applyPortableSettings(Context app, Instance inst, TemplateLogic.TemplateSpec template) {
        applySettings(app, inst, template, true, true);
    }

    static boolean applyBaseInstanceSettings(Context app, Instance inst, TemplateLogic.TemplateSpec template) {
        return applySettings(app, inst, template, true, false);
    }

    static boolean applyAppCustomizations(Context app, Instance inst, TemplateLogic.TemplateSpec template) {
        return applySettings(app, inst, template, false, true);
    }

    private static boolean applySettings(Context app, Instance inst, TemplateLogic.TemplateSpec template,
                                         boolean applyBase, boolean applyApps) {
        if (inst == null || template == null || (!applyBase && !applyApps)) return false;
        boolean baseChanged = false;
        boolean appsChanged = false;
        boolean upgradedToDesktop = false;
        if (applyBase) {
            if (GuestConfigLogic.BASE_PROFILE_DESKTOP.equals(template.baseProfile)
                    && GuestConfigLogic.BASE_PROFILE_CLI.equals(inst.effectiveBaseProfile())) {
                inst.baseProfile = GuestConfigLogic.BASE_PROFILE_DESKTOP;
                baseChanged = true;
                upgradedToDesktop = true;
            }
            if (template.extraEnv != null && !template.extraEnv.trim().isEmpty()) {
                String merged = TemplateLogic.mergeExtraEnv(inst.extraEnv, template.extraEnv);
                if (!merged.equals(inst.extraEnv != null ? inst.extraEnv : "")) {
                    inst.extraEnv = merged;
                    baseChanged = true;
                }
            }
            if (template.lang != null && !template.lang.isEmpty()) { inst.lang = template.lang; baseChanged = true; }
            if (template.zink != null) { inst.zink = template.zink; baseChanged = true; }
            if (template.compatGlycin != null) { inst.compatGlycin = template.compatGlycin; baseChanged = true; }
            if (template.compatSandbox != null) { inst.compatSandbox = template.compatSandbox; baseChanged = true; }
            if (template.scale120 > 0) { inst.scale120 = ViewportLayoutLogic.clampScale120(template.scale120); baseChanged = true; }
            if (template.shell != null && !template.shell.isEmpty()) {
                boolean ok = "/bin/bash".equals(template.shell) || "/bin/sh".equals(template.shell);
                if (!ok) {
                    File shFile = GuestPathResolver.resolveGuestPath(inst.rootfsDir(), template.shell);
                    ok = shFile != null && shFile.isFile();
                }
                if (ok) { inst.shell = template.shell; baseChanged = true; }
            }
        }
        if (applyApps) {
            for (Map.Entry<String, TemplateLogic.TemplateAppOverride> e : template.appOverrides.entrySet()) {
                if (e.getKey() != null && !e.getKey().isEmpty() && e.getValue() != null && !e.getValue().isEmpty()) {
                    inst.appOverrides.put(e.getKey(), TemplateStore.toInstanceOverride(e.getValue()));
                    appsChanged = true;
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
                appsChanged = true;
            }
        }
        if (baseChanged || appsChanged) {
            persistAndSyncSettings(app, inst, baseChanged);
            if (upgradedToDesktop && Looper.myLooper() == Looper.getMainLooper()) {
                Toast.makeText(app, I18n.t(S.tapply_base_upgraded_desktop), Toast.LENGTH_LONG).show();
            }
            return true;
        }
        return false;
    }

    private static void persistAndSyncSettings(Context app, Instance inst, boolean baseChanged) {
        InstanceStore.save(app);
        if (baseChanged) {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                FlakeAssetSync.syncRuntimeConfigAsync(app, inst);
            } else {
                FlakeAssetSync.syncRuntimeConfig(app, inst);
            }
        }
        WaylandServer.refreshAppOverrides(inst);
        AppCatalog.invalidate(inst.id);
    }

    static String describePortableSettings(TemplateLogic.TemplateSpec t) {
        return describePortableSettings(t, true, true);
    }

    static String describePortableSettings(TemplateLogic.TemplateSpec t,
                                           boolean includeBase, boolean includeApps) {
        List<String> parts = new ArrayList<>();
        if (includeBase) {
            if (t.baseProfile != null && !t.baseProfile.isEmpty()) {
                String bpLabel = GuestConfigLogic.BASE_PROFILE_CLI.equals(t.baseProfile)
                    ? I18n.t(S.inst_base_cli_short) : I18n.t(S.inst_base_desktop_short);
                parts.add(I18n.t(S.tapply_desc_base_profile, bpLabel));
            }
            if (t.extraEnv != null && !t.extraEnv.trim().isEmpty()) parts.add(I18n.t(S.tapply_desc_extra_env));
            if (t.lang != null && !t.lang.isEmpty()) parts.add("LANG=" + t.lang);
            if (t.scale120 > 0) parts.add(I18n.t(S.tapply_desc_scale, ViewportLayoutLogic.formatScale(t.scale120)));
            String on = I18n.t(S.tapply_desc_on), off = I18n.t(S.tapply_desc_off);
            if (t.zink != null) parts.add("Zink=" + (t.zink ? on : off));
            if (t.compatGlycin != null) parts.add(I18n.t(S.tapply_desc_glycin, t.compatGlycin ? on : off));
            if (t.compatSandbox != null) parts.add(I18n.t(S.tapply_desc_sandbox, t.compatSandbox ? on : off));
            if (t.shell != null && !t.shell.isEmpty()) parts.add("Shell=" + t.shell);
        }
        if (includeApps) {
            if (!t.appOverrides.isEmpty()) {
                int n = t.appOverrides.size();
                parts.add(I18n.p(S.tapply_desc_overrides_one, S.tapply_desc_overrides_other, n, n));
            }
            if (!t.customApps.isEmpty()) {
                int n = t.customApps.size();
                parts.add(I18n.p(S.tapply_desc_custom_apps_one, S.tapply_desc_custom_apps_other, n, n));
            }
        }
        return String.join(" · ", parts);
    }

    /* ======================== STEP 3: PREFLIGHT & CONFIRMATION ======================== */

    private static void startPreflight(Activity act, UiKit.Palette p, Instance inst,
                                       TemplateLogic.TemplateSpec template,
                                       boolean isNewInstance, boolean settingsApplied,
                                       Consumer<Boolean> done) {
        Context app = act.getApplicationContext();
        TemplateLogic.SystemFilterResult sysRes = TemplateLogic.filterPackagesForSystem(
            template.packages, NixStoreRepo.currentSystem());

        HttpClient.CancelToken cancel = new HttpClient.CancelToken();
        UiKit.ProgressDialog pd = UiKit.styledProgressDialog(act, p, I18n.t(S.tapply_preflight_title),
            I18n.t(S.tapply_preflight_checking), cancel::cancel);

        Thread worker = new Thread(() -> {
            try {
                Set<String> installedAttrs = TemplateLogic.collectInstalledAttrs(NixStoreRepo.listInstalled(app, inst));
                TemplateLogic.MissingFilterResult missRes = TemplateLogic.selectMissingPackages(sysRes.supported, installedAttrs);

                if (missRes.missing.isEmpty()) {
                    boolean canApplyBase = template.hasBaseInstanceSettings();
                    boolean canApplyApps = TemplateLogic.shouldApplyAppCustomizationsWhenNoMissing(
                        template, missRes.alreadyInstalled.size());
                    act.runOnUiThread(() -> {
                        boolean applied = settingsApplied;
                        if (isNewInstance && canApplyApps && applyAppCustomizations(app, inst, template)) {
                            applied = true;
                        }
                        pd.dismiss();
                        if (act.isFinishing() || act.isDestroyed()) return;
                        if (!isNewInstance && (canApplyBase || canApplyApps)) {
                            confirmAndApplySettingsOnly(act, p, inst, template, canApplyBase, canApplyApps, done);
                        } else {
                            int skipN = sysRes.skippedUnsupported.size();
                            String msg = skipN == 0 ? I18n.t(S.tapply_all_installed)
                                : I18n.p(S.tapply_all_installed_skipped_one, S.tapply_all_installed_skipped_other, skipN, skipN);
                            Toast.makeText(act, msg, Toast.LENGTH_LONG).show();
                            done.accept(applied);
                        }
                    });
                    return;
                }

                FlakeAssetSync.syncRuntimeConfig(app, inst);

                Map<String, NixStoreLogic.SourceSpec> sourceById = new HashMap<>();
                for (NixStoreLogic.SourceSpec s : NixStoreRepo.allSources(app)) sourceById.put(s.id, s);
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

                    NixStoreLogic.SourceSpec spec = sourceById.get(pkg.sourceId);
                    if (spec == null) {
                        items.add(new PreflightItem(pkg, null, null, null, false, false, STATUS_ERROR,
                            I18n.t(S.tapply_err_source_not_found, pkg.sourceId), false));
                        continue;
                    }
                    String prevFetchErr = sourceFetchErrs.get(spec.id);
                    if (prevFetchErr != null) {
                        items.add(new PreflightItem(pkg, spec, null, null, false, false, STATUS_ERROR, prevFetchErr, false));
                        continue;
                    }

                    NixStoreLogic.SourceState src = null;
                    try {
                        src = fetchedSources.get(spec.id);
                        if (src == null) {
                            if (spec.isFlake()) {
                                try {
                                    src = NixStoreRepo.ensureFlakeSourceFetched(app, inst, spec, cancel, onStepLine);
                                } catch (HttpClient.CancelledException ce) {
                                    throw ce;
                                } catch (Throwable fetchErr) {
                                    String errMsg = fetchErr.getMessage() != null ? fetchErr.getMessage() : fetchErr.toString();
                                    sourceFetchErrs.put(spec.id, errMsg);
                                    items.add(new PreflightItem(pkg, spec, null, null, false, false, STATUS_ERROR, errMsg, false));
                                    continue;
                                }
                            } else {
                                src = NixStoreRepo.loadSource(app, spec.id);
                            }
                            fetchedSources.put(spec.id, src);
                        }
                        String flakeRef = NixStoreRepo.resolveFlakeRef(app, spec, src);
                        if (flakeRef.isEmpty()) {
                            items.add(new PreflightItem(pkg, spec, src, null, false, false, STATUS_ERROR,
                                I18n.t(S.tapply_err_source_unfetched, spec.name), false));
                            continue;
                        }

                        NixStoreLogic.DryRunPlan plan = NixStoreRepo.probePackage(
                            app, inst, spec, src, flakeRef, pkg.attr, pkg.allowUnfree, cancel, onStepLine);
                        boolean needsUnfree = plan.unfreeBlocked || pkg.allowUnfree;
                        if (plan.unfreeBlocked && !pkg.allowUnfree) {
                            plan = NixStoreRepo.probePackage(
                                app, inst, spec, src, flakeRef, pkg.attr, true, cancel, onStepLine);
                        }
                        boolean canUseOronixGlue = template.official || template.allowVerifiedOronixGlue;
                        items.add(classifyPreflight(canUseOronixGlue, pkg, spec, src, plan, needsUnfree));
                    } catch (HttpClient.CancelledException ce) {
                        throw ce;
                    } catch (Throwable t) {
                        items.add(new PreflightItem(pkg, spec, src, null, false, false, STATUS_ERROR,
                            t.getMessage() != null ? t.getMessage() : t.toString(), false));
                    }
                }

                act.runOnUiThread(() -> {
                    pd.dismiss();
                    if (act.isFinishing() || act.isDestroyed()) return;
                    int greenReadyCnt = 0, unfreeCnt = 0, needsBuildCnt = 0, errorCnt = 0;
                    for (PreflightItem it : items) {
                        if (it.status == STATUS_READY && it.greenLightEligible) greenReadyCnt++;
                        else if (it.status == STATUS_UNFREE) unfreeCnt++;
                        else if (it.status == STATUS_NEEDS_BUILD) needsBuildCnt++;
                        else errorCnt++;
                    }
                    boolean hasBlockingWarnings = !missRes.alreadyInstalled.isEmpty();
                    if (TemplateLogic.isGreenLightAutoInstall(template.official, isNewInstance, items.size(),
                            greenReadyCnt, unfreeCnt, needsBuildCnt, errorCnt,
                            sysRes.skippedUnsupported.size(), hasBlockingWarnings)) {
                        executeBatchInstall(act, p, inst, template, items, new ArrayList<>(),
                            new ArrayList<>(), settingsApplied, template.hasAppCustomizations(), false,
                            missRes.alreadyInstalled.size(), false, true, done);
                        return;
                    }
                    showPreflightDialog(act, p, inst, template, items,
                        missRes.alreadyInstalled, sysRes.skippedUnsupported, isNewInstance, settingsApplied, done);
                });
            } catch (HttpClient.CancelledException ignored) {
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

    private static PreflightItem classifyPreflight(boolean official, TemplateLogic.TemplatePkg pkg,
                                                   NixStoreLogic.SourceSpec spec,
                                                   NixStoreLogic.SourceState src, NixStoreLogic.DryRunPlan plan,
                                                   boolean needsUnfree) {
        if (!plan.error.isEmpty()) {
            return new PreflightItem(pkg, spec, src, plan, needsUnfree, false, STATUS_ERROR, plan.error, false);
        }
        if (plan.truncated) {
            int bn = Math.max(plan.declaredBuildCount, Math.max(1, plan.toBuild.size()));
            return new PreflightItem(pkg, spec, src, plan, needsUnfree, false, STATUS_NEEDS_BUILD,
                I18n.p(S.tapply_needs_build_one, S.tapply_needs_build_other, bn, bn), false);
        }
        if (!plan.toBuild.isEmpty()) {
            int bn = plan.toBuild.size();
            if (official && pkg.allowLocalBuild && NixStoreRepo.canBuildVerifiedOronixGlue(spec, pkg.attr, plan)) {
                int fn = plan.toFetch.size();
                String sz = fn == 0 ? I18n.t(S.tapply_in_shared_store_nodl)
                    : (plan.fetchSummary.isEmpty()
                        ? I18n.p(S.tapply_fetch_items_one, S.tapply_fetch_items_other, fn, fn)
                        : plan.fetchSummary);
                String note = I18n.p(S.tapply_local_glue_note_one, S.tapply_local_glue_note_other, bn, bn, sz);
                boolean green = TemplateLogic.isGreenLightItem(pkg, plan, needsUnfree, true);
                return new PreflightItem(pkg, spec, src, plan, needsUnfree, true,
                    needsUnfree ? STATUS_UNFREE : STATUS_READY,
                    needsUnfree ? I18n.t(S.tapply_unfree_note, note) : note, green);
            }
            return new PreflightItem(pkg, spec, src, plan, needsUnfree, false, STATUS_NEEDS_BUILD,
                I18n.p(S.tapply_needs_build_one, S.tapply_needs_build_other, bn, bn), false);
        }
        if (!plan.isCacheHit()) {
            return new PreflightItem(pkg, spec, src, plan, needsUnfree, false, STATUS_ERROR,
                I18n.t(S.tapply_unknown_error), false);
        }
        int fn = plan.toFetch.size();
        String fetchText = plan.fetchSummary.isEmpty()
            ? I18n.p(S.tapply_fetch_items_one, S.tapply_fetch_items_other, fn, fn)
            : plan.fetchSummary;
        if (needsUnfree) {
            String sz = plan.isAlreadyInStore() ? I18n.t(S.tapply_in_shared_store) : fetchText;
            return new PreflightItem(pkg, spec, src, plan, true, false, STATUS_UNFREE,
                I18n.t(S.tapply_unfree_note, sz), false);
        }
        String sz = plan.isAlreadyInStore() ? I18n.t(S.tapply_in_shared_store_nodl)
            : I18n.t(S.tapply_cache_hit_note, fetchText);
        boolean green = TemplateLogic.isGreenLightItem(pkg, plan, false, false);
        return new PreflightItem(pkg, spec, src, plan, false, false, STATUS_READY, sz, green);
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
        if (!template.official) {
            String srcName = (template.sourceName != null && !template.sourceName.isEmpty())
                ? template.sourceName : template.sourceId;
            meta.append('\n').append(I18n.t(S.tpl_badge_third_party_source, srcName));
        }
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
            head.addView(UiKit.text(act, it.pkg.attr, 13.5f, p.textPrimary, Typeface.MONOSPACE),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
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
        if (TemplateLogic.shouldShowMergeSettingsCheckbox(
                template, isNewInstance, readyCnt, unfreeCnt, alreadyInstalled.size())) {
            mergeSettingsCb = new CheckBox(act);
            mergeSettingsCb.setTextColor(p.textPrimary);
            mergeSettingsCb.setTextSize(13f);
            mergeSettingsCb.setChecked(true);
            body.addView(mergeSettingsCb, UiKit.lpMatchWrap(act, 8, 0));
        } else {
            mergeSettingsCb = null;
        }

        TextView guardNote = UiKit.text(act, I18n.t(S.tapply_guard_note), 11.5f, p.textTertiary, UiKit.SANS);
        guardNote.setPadding(dp(act, 2), dp(act, 8), dp(act, 2), 0);
        body.addView(guardNote);

        ScrollView sv = UiKit.cappedScrollView(act, 0.56f);
        sv.addView(body);

        UiKit.StyledDialog sd = UiKit.styledDialog(act, p, I18n.t(S.tapply_confirm_title), sv);
        sd.dialog.setCancelable(false);
        sd.addAction(I18n.t(isNewInstance ? S.tapply_install_later : S.common_cancel),
            p.surfaceMuted, p.textSecondary, p.surfacePressed, () -> {
                sd.dismiss();
                done.accept(settingsApplied);
            });

        final LinearLayout[] installBtnRef = { null };
        final int finalReadyCnt = readyCnt;
        final int finalUnfreeCnt = unfreeCnt;
        final int alreadyInstalledCnt = alreadyInstalled.size();
        final boolean canMergeOnly = TemplateLogic.canMergeSettingsWithoutInstall(template, alreadyInstalledCnt);
        Runnable syncBtn = () -> {
            boolean allowUnfree = unfreeCb != null && unfreeCb.isChecked();
            int n = finalReadyCnt + (allowUnfree ? finalUnfreeCnt : 0);
            if (mergeSettingsCb != null) {
                boolean hasBase = template.hasBaseInstanceSettings();
                boolean includeApps = TemplateLogic.willMergeIncludeAppCustomizations(
                    template, n, alreadyInstalledCnt);
                boolean descApps = includeApps || !hasBase;
                mergeSettingsCb.setText(I18n.t(S.tapply_merge_settings_cb,
                    describePortableSettings(template, hasBase, descApps)));
                boolean cbEnabled = n > 0 || canMergeOnly;
                mergeSettingsCb.setEnabled(cbEnabled);
                mergeSettingsCb.setAlpha(cbEnabled ? 1f : 0.5f);
            }
            boolean applySet = mergeSettingsCb != null && mergeSettingsCb.isEnabled() && mergeSettingsCb.isChecked();
            LinearLayout btn = installBtnRef[0];
            if (btn == null) return;
            TextView tv = (TextView) btn.getChildAt(btn.getChildCount() - 1);
            if (n > 0) {
                tv.setText(I18n.t(S.tapply_start_install_n, n));
                btn.setEnabled(true);
                btn.setAlpha(1f);
            } else if (applySet && canMergeOnly) {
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
            boolean applySet = mergeSettingsCb != null && mergeSettingsCb.isEnabled() && mergeSettingsCb.isChecked();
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
            boolean curSettingsApplied = settingsApplied;
            if (toInstall.isEmpty()) {
                if (applySet) {
                    boolean applyBase = template.hasBaseInstanceSettings();
                    boolean applyApps = TemplateLogic.shouldApplyAppCustomizationsWhenNoMissing(
                        template, alreadyInstalledCnt);
                    if ((applyBase || applyApps)
                            && applySettings(act.getApplicationContext(), inst, template, applyBase, applyApps)) {
                        curSettingsApplied = true;
                        Toast.makeText(act, I18n.t(S.tapply_settings_merged), Toast.LENGTH_SHORT).show();
                    }
                }
                done.accept(curSettingsApplied);
                return;
            }
            if (applySet && template.hasBaseInstanceSettings()
                    && applyBaseInstanceSettings(act.getApplicationContext(), inst, template)) {
                curSettingsApplied = true;
            }
            boolean wantAppCustomizations = (isNewInstance || applySet) && template.hasAppCustomizations();
            executeBatchInstall(act, p, inst, template, toInstall, new ArrayList<>(), skipped,
                curSettingsApplied, wantAppCustomizations, false, alreadyInstalledCnt, false, false, done);
        });
        if (unfreeCb != null) unfreeCb.setOnCheckedChangeListener((b, c) -> syncBtn.run());
        if (mergeSettingsCb != null) mergeSettingsCb.setOnCheckedChangeListener((b, c) -> syncBtn.run());
        syncBtn.run();
        sd.show();
    }

    /* ======================== STEP 4: BATCH INSTALL & RETRY ======================== */

    private static void executeBatchInstall(Activity act, UiKit.Palette p, Instance inst,
                                            TemplateLogic.TemplateSpec template,
                                            List<PreflightItem> queue, List<String> prevSucceeded,
                                            List<String> skipped, boolean settingsApplied,
                                            boolean wantAppCustomizations, boolean appCustomizationsApplied,
                                            int alreadyInstalledCount,
                                            boolean reprobeBeforeInstall, boolean greenLightAutoInstall,
                                            Consumer<Boolean> done) {
        Context app = act.getApplicationContext();
        HttpClient.CancelToken cancel = new HttpClient.CancelToken();
        int qSize = queue.size();
        UiKit.ProgressDialog pd = UiKit.styledProgressDialog(act, p, I18n.t(S.tapply_applying_title),
            I18n.p(S.tapply_preparing_install_one, S.tapply_preparing_install_other, qSize, qSize), cancel::cancel);

        Thread worker = new Thread(() -> {
            List<String> succeeded = new ArrayList<>(prevSucceeded);
            List<FailedInstall> failed = new ArrayList<>();
            boolean cancelled = false;
            int total = queue.size();

            if (reprobeBeforeInstall) FlakeAssetSync.syncRuntimeConfig(app, inst);

            for (int i = 0; i < total; i++) {
                if (cancel.isCancelled()) {
                    cancelled = true;
                    for (int j = i; j < total; j++) failed.add(new FailedInstall(queue.get(j), I18n.t(S.tapply_cancelled_reason)));
                    break;
                }
                PreflightItem it = queue.get(i);
                int idx = i + 1;
                int basePct = Math.max(5, (i * 100) / total);
                Consumer<String> onStepLine = line -> act.runOnUiThread(() -> {
                    if (!act.isFinishing() && !act.isDestroyed() && pd.isShowing()) {
                        pd.update(I18n.t(S.tapply_installing_step_line, idx, total, it.pkg.attr, line), basePct);
                    }
                });
                act.runOnUiThread(() -> {
                    if (!act.isFinishing() && !act.isDestroyed() && pd.isShowing()) {
                        pd.update(I18n.t(reprobeBeforeInstall ? S.tapply_preflight_step : S.tapply_installing_step,
                            idx, total, it.pkg.attr), basePct);
                    }
                });
                try {
                    NixStoreLogic.SourceState effSrc = it.src;
                    NixStoreLogic.DryRunPlan effPlan = it.plan;
                    boolean canUseOronixGlue = template.official || template.allowVerifiedOronixGlue;
                    boolean effAllowLocal = canUseOronixGlue && it.allowLocalBuild;
                    String flakeRef = NixStoreRepo.resolveFlakeRef(app, it.spec, effSrc);

                    if (reprobeBeforeInstall) {
                        effPlan = NixStoreRepo.probePackage(
                            app, inst, it.spec, effSrc, flakeRef, it.pkg.attr, it.requiresUnfreeConsent, cancel, onStepLine);
                        if (!effPlan.error.isEmpty()) { failed.add(new FailedInstall(it, effPlan.error)); continue; }
                        if (effPlan.unfreeBlocked) {
                            failed.add(new FailedInstall(it, I18n.t(S.tapply_skip_unfree_unchecked, it.pkg.attr)));
                            continue;
                        }
                        if (effPlan.truncated) {
                            int bn = Math.max(effPlan.declaredBuildCount, Math.max(1, effPlan.toBuild.size()));
                            failed.add(new FailedInstall(it, I18n.p(S.tapply_needs_build_one, S.tapply_needs_build_other, bn, bn)));
                            continue;
                        }
                        if (!effPlan.toBuild.isEmpty()) {
                            if (canUseOronixGlue && it.pkg.allowLocalBuild
                                    && NixStoreRepo.canBuildVerifiedOronixGlue(it.spec, it.pkg.attr, effPlan)) {
                                effAllowLocal = true;
                            } else {
                                int bn = effPlan.toBuild.size();
                                failed.add(new FailedInstall(it, I18n.p(S.tapply_needs_build_one, S.tapply_needs_build_other, bn, bn)));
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
                                pd.update(I18n.t(S.tapply_installing_step, idx, total, it.pkg.attr), basePct);
                            }
                        });
                    }

                    boolean primaryOnly = effPlan != null && !effPlan.usedFallback;
                    boolean allowFallback = effPlan != null && !effPlan.skippedCaches.isEmpty();
                    List<String> preFetch = (effAllowLocal && effPlan != null) ? effPlan.toFetch : null;
                    NixStoreRepo.installPackage(
                        app, inst, it.spec, effSrc, flakeRef, it.pkg.attr, "",
                        effAllowLocal /* strict --max-jobs 0 except verified official glue */,
                        effAllowLocal /* two-phase: pre-realize toFetch with --max-jobs 0, then build glue --offline */,
                        preFetch, it.requiresUnfreeConsent, primaryOnly, allowFallback, cancel, onStepLine);
                    succeeded.add(it.pkg.attr);
                } catch (HttpClient.CancelledException ce) {
                    cancelled = true;
                    for (int j = i; j < total; j++) failed.add(new FailedInstall(queue.get(j), I18n.t(S.tapply_cancelled_reason)));
                    break;
                } catch (Throwable t) {
                    String err = t.getMessage() != null ? t.getMessage() : t.toString();
                    GuestCommandRunner.GuestCommandException gce = ReliabilityUi.findGuestCommandException(t);
                    ReliabilityMonitor.Incident sigInc = null;
                    if (gce != null && gce.exitCode == 137) {
                        sigInc = gce.incident != null ? gce.incident : ReliabilityMonitor.findRecentIncident(inst.id, 30_000L);
                    }
                    failed.add(new FailedInstall(it, err, sigInc));
                }
            }

            AppCatalog.invalidate(inst.id);
            FlakeAssetSync.syncRuntimeConfig(app, inst);

            boolean shouldApplyApps = TemplateLogic.shouldApplyAppCustomizationsAfterBatch(
                template, wantAppCustomizations, appCustomizationsApplied, succeeded.size(), alreadyInstalledCount);
            boolean nextAppsApplied = appCustomizationsApplied || shouldApplyApps;
            boolean wasCancelled = cancelled;
            act.runOnUiThread(() -> {
                boolean appsChangedNow = shouldApplyApps && applyAppCustomizations(app, inst, template);
                boolean nextSettingsApplied = settingsApplied || appsChangedNow;
                pd.dismiss();
                if (act.isFinishing() || act.isDestroyed()) return;
                if (TemplateLogic.shouldSkipSummaryDialog(greenLightAutoInstall, wasCancelled,
                        succeeded.size(), failed.size(), skipped.size())) {
                    Toast.makeText(act, I18n.t(S.tapply_auto_done_toast, template.name), Toast.LENGTH_SHORT).show();
                    done.accept(true);
                    return;
                }
                showSummaryDialog(act, p, inst, template, succeeded, skipped, failed, wasCancelled,
                    nextSettingsApplied, wantAppCustomizations, nextAppsApplied, alreadyInstalledCount, done);
            });
        }, "TemplateBatchInstall");
        worker.setDaemon(true);
        worker.start();
    }

    private static void showSummaryDialog(Activity act, UiKit.Palette p, Instance inst,
                                          TemplateLogic.TemplateSpec template,
                                          List<String> succeeded, List<String> skipped,
                                          List<FailedInstall> failed, boolean cancelled,
                                          boolean settingsApplied, boolean wantAppCustomizations,
                                          boolean appCustomizationsApplied, int alreadyInstalledCount,
                                          Consumer<Boolean> done) {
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

        UiKit.StyledDialog sd = UiKit.styledDialog(act, p, template.name, sv);
        sd.dialog.setCancelable(false);
        ReliabilityMonitor.Incident firstSigkill = null;
        for (FailedInstall f : failed) {
            if (f.sigkillIncident != null) { firstSigkill = f.sigkillIncident; break; }
        }
        if (firstSigkill != null) {
            final ReliabilityMonitor.Incident incRef = firstSigkill;
            sd.addAction(I18n.t(S.rel_btn_diagnose_fix), p.dangerSoft, p.danger, p.surfacePressed, () ->
                ReliabilityUi.showSigkillDialog(act, p, incRef));
        }
        if (!failed.isEmpty()) {
            sd.addAction(I18n.t(S.tapply_retry_failed), p.surfaceMuted, p.accentText, p.surfacePressed, () -> {
                sd.dismiss();
                List<PreflightItem> retryQueue = new ArrayList<>(failed.size());
                for (FailedInstall f : failed) retryQueue.add(f.item);
                executeBatchInstall(act, p, inst, template, retryQueue, succeeded, skipped,
                    settingsApplied, wantAppCustomizations, appCustomizationsApplied, alreadyInstalledCount,
                    true /* re-run preflight on Retry */, false, done);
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
