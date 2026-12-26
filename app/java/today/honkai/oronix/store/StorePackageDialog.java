package today.honkai.oronix.store;

import android.content.Context;
import android.graphics.Typeface;
import android.os.Handler;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.text.SimpleDateFormat;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;
import today.honkai.oronix.I18n;
import today.honkai.oronix.S;
import today.honkai.oronix.core.HttpClient;
import today.honkai.oronix.core.NixCommonLogic;
import today.honkai.oronix.distro.Instance;
import today.honkai.oronix.platform.ReliabilityMonitor;
import today.honkai.oronix.platform.ReliabilityUi;
import today.honkai.oronix.ui.AsyncActionRunner;
import today.honkai.oronix.ui.SettingsSectionActivity;
import today.honkai.oronix.ui.UiKit;

/**
 * Modal workflows extracted from {@link StoreActivity}:
 * dry-run cache probe & install, verified Oronix glue two-phase install, local build confirmation,
 * installed package details, per-package rollback/history, source rev history, and whitelist add.
 */
final class StorePackageDialog {
    interface Host {
        StoreActivity activity();
        UiKit.Palette palette();
        Handler mainHandler();
        Instance instance();
        String instanceId();
        NixStoreLogic.SourceSpec sourceSpec();
        NixStoreLogic.SourceState sourceState();
        int indexedCount();
        boolean isWhitelisted(String attr);
        void setWhitelisted(String attr, boolean allow);
        NixStoreLogic.InstalledPkg findInstalled(String attr);
        NixStoreRepo.UpdateInfo findUpdate(String profileKey);
        List<NixStoreLogic.PkgVersion> findHistory(String profileKey);
        void startRefreshSource();
        void confirmRemove(NixStoreLogic.InstalledPkg pkg);
        void reloadStateAsync();
        <T> void runCancellableOp(String title, boolean cancellable,
                                  StoreActivity.OpBody<T> body, Consumer<T> onDone);
        <T> void runCancellableOp(String title, boolean cancellable,
                                  StoreActivity.OpBody<T> body, Consumer<T> onDone,
                                  Consumer<Throwable> onError);
    }

    private StorePackageDialog() {}

    /* ======================== SOURCE HISTORY & SWITCH ======================== */

    static void showSourceHistoryDialog(Host host) {
        NixStoreLogic.SourceSpec spec = host.sourceSpec();
        NixStoreLogic.SourceState state = host.sourceState();
        if (spec == null || state == null) return;
        StoreActivity act = host.activity();
        UiKit.Palette p = host.palette();

        LinearLayout box = new LinearLayout(act);
        box.setOrientation(LinearLayout.VERTICAL);

        String curTime = formatShortTime(state.updatedAtMs);
        int cnt = host.indexedCount();
        String countPart = cnt >= 0
            ? I18n.p(S.source_pkg_short_one, S.source_pkg_short_other, cnt, cnt)
            : I18n.t(S.source_index_not_fetched);
        String curLine = I18n.t(S.store_cur_ver_prefix, state.shortRev())
            + (curTime.isEmpty() ? "" : (" · " + curTime))
            + " · " + countPart;
        box.addView(UiKit.text(act, curLine, 13f, p.textPrimary, UiKit.SANS_MED));
        TextView hint = UiKit.text(act, I18n.t(S.store_history_hint), 12f, p.textSecondary, UiKit.SANS);
        hint.setPadding(0, dp(act, 4), 0, dp(act, 10));
        box.addView(hint);

        final UiKit.StyledDialog[] dlgRef = { null };
        List<NixStoreLogic.SourceRev> hist = state.history;
        if (hist.isEmpty()) {
            box.addView(UiKit.text(act, I18n.t(S.store_history_empty, NixStoreLogic.MAX_SOURCE_HISTORY),
                13f, p.textTertiary, UiKit.SANS));
        } else {
            for (NixStoreLogic.SourceRev h : hist) {
                int avail = NixStoreRepo.sourceRevAvailability(act, spec, h);
                String status = I18n.t(avail == NixStoreRepo.AVAIL_LOCAL ? S.store_avail_local_switch
                    : (avail == NixStoreRepo.AVAIL_REMOTE ? S.store_avail_remote_refetch : S.store_avail_none_rollback));
                String t = formatShortTime(h.updatedAtMs);
                String sub = (t.isEmpty() ? "" : (t + " · ")) + status;
                box.addView(buildDialogActionRow(act, p, h.shortRev(), sub, avail != NixStoreRepo.AVAIL_NONE, v -> {
                    if (avail == NixStoreRepo.AVAIL_NONE) {
                        String reason = I18n.t(spec.isChannel() ? S.store_err_gc_channel : S.store_err_gc_flake);
                        Toast.makeText(act, reason, Toast.LENGTH_LONG).show();
                        return;
                    }
                    if (dlgRef[0] != null) dlgRef[0].dismiss();
                    confirmSwitchSourceRev(host, spec, h, avail == NixStoreRepo.AVAIL_REMOTE);
                }));
            }
        }

        ScrollView sv = UiKit.cappedScrollView(act, 0.6f);
        sv.addView(box);
        UiKit.StyledDialog sd = UiKit.styledDialog(act, p, I18n.t(S.store_source_history_title, spec.name), sv);
        dlgRef[0] = sd;
        sd.addSecondaryAction(p, I18n.t(S.store_update_to_latest), () -> {
            sd.dismiss();
            host.startRefreshSource();
        });
        sd.addPrimaryAction(p, I18n.t(S.common_close), sd::dismiss);
        sd.show();
    }

    private static void confirmSwitchSourceRev(Host host, NixStoreLogic.SourceSpec spec,
                                               NixStoreLogic.SourceRev target, boolean remote) {
        StoreActivity act = host.activity();
        UiKit.Palette p = host.palette();
        String msg = I18n.t(S.store_switch_rev_msg, spec.name, target.shortRev());
        if (remote) {
            msg += "\n\n" + I18n.t(S.store_switch_rev_remote);
            if (!spec.indexUrl.isEmpty()) msg += I18n.t(S.store_switch_rev_ext_index);
        }
        UiKit.styledConfirmDialog(act, p, I18n.t(S.store_switch_rev_title), msg,
            I18n.t(remote ? S.store_fetch_and_switch : S.store_switch_btn), false,
            () -> host.runCancellableOp(I18n.t(S.store_op_switch_source), true,
                (cancel, onStatus) -> NixStoreRepo.switchSourceToRev(
                    act.getApplicationContext(), host.instance(), spec.id, target, cancel, onStatus),
                res -> {
                    Toast.makeText(act, I18n.t(S.store_switched_rev, res.source.shortRev(), res.packageCount), Toast.LENGTH_SHORT).show();
                    host.reloadStateAsync();
                }));
    }

    /* ======================== WHITELIST ADD ======================== */

    static void showAddWhitelistDialog(Host host) {
        StoreActivity act = host.activity();
        UiKit.Palette p = host.palette();
        UiKit.InputField attrField = UiKit.inputField(act, p, null, I18n.t(S.store_wl_input_hint), "", false);
        attrField.setMonospace();
        UiKit.StyledDialog sd = UiKit.styledDialog(act, p, I18n.t(S.store_wl_add_title), attrField.root);
        sd.addSecondaryAction(p, I18n.t(S.common_cancel), sd::dismiss);
        sd.addPrimaryAction(p, I18n.t(S.common_add), () -> {
            String attr = attrField.getTrimmed();
            if (!NixStoreLogic.isValidAttr(attr)) {
                attrField.setError(I18n.t(S.store_err_attr_invalid));
                return;
            }
            host.setWhitelisted(attr, true);
            sd.dismiss();
        });
        sd.show();
    }

    /* ======================== PACKAGE PROBE & INSTALL ======================== */

    static void showPackageDialog(Host host, NixStoreLogic.PkgRow row) {
        showPackageDialog(host, host.sourceSpec(), host.sourceState(), row, null, "", false);
    }

    static void showPackageDialog(Host host, NixStoreLogic.SourceSpec targetSpec, NixStoreLogic.SourceState targetState,
                                  NixStoreLogic.PkgRow row, NixStoreLogic.InstalledPkg explicitExisting,
                                  String overrideFlakeRef, boolean isSwitch) {
        StoreActivity act = host.activity();
        UiKit.Palette p = host.palette();
        Handler main = host.mainHandler();

        LinearLayout box = new LinearLayout(act);
        box.setOrientation(LinearLayout.VERTICAL);

        final NixStoreLogic.SourceState[] curState = { targetState };
        String sid = targetState != null && !targetState.sourceId.isEmpty() ? targetState.sourceId : targetSpec.id;
        TextView metaTv = UiKit.text(act, formatPkgMeta(row, sid, targetState), 12.5f, p.textSecondary, UiKit.SANS_MED);
        box.addView(metaTv);
        if (!row.description.isEmpty()) {
            TextView dv = UiKit.text(act, row.description, 13.5f, p.textPrimary, UiKit.SANS);
            dv.setPadding(0, dp(act, 8), 0, 0);
            box.addView(dv);
        }

        final String fhsBase = NixStoreLogic.fhsBaseAttr(row.attr);
        final TextView[] fhsAltBtn = { null };
        if (!fhsBase.isEmpty()) {
            LinearLayout warn = new LinearLayout(act);
            warn.setOrientation(LinearLayout.VERTICAL);
            warn.setBackground(UiKit.roundRect(act, p.accentSoft, 10f));
            warn.setPadding(dp(act, 12), dp(act, 10), dp(act, 12), dp(act, 10));
            warn.addView(UiKit.text(act, I18n.t(S.store_fhs_warn, fhsBase), 12.5f, p.textPrimary, UiKit.SANS));
            TextView altBtn = UiKit.text(act, I18n.t(S.store_fhs_switch, fhsBase), 13f, p.accentText, UiKit.SANS_MED);
            altBtn.setPadding(0, dp(act, 6), 0, dp(act, 2));
            altBtn.setClickable(true);
            altBtn.setFocusable(true);
            altBtn.setVisibility(View.GONE);
            warn.addView(altBtn);
            fhsAltBtn[0] = altBtn;
            box.addView(warn, UiKit.lpMatchWrap(act, 10, 0));
        }

        LinearLayout probeRow = new LinearLayout(act);
        probeRow.setOrientation(LinearLayout.HORIZONTAL);
        probeRow.setGravity(Gravity.CENTER_VERTICAL);
        ProgressBar pb = new ProgressBar(act, null, android.R.attr.progressBarStyleSmall);
        probeRow.addView(pb);
        TextView probeMsg = UiKit.text(act, I18n.t(S.store_probe_preparing), 13f, p.textSecondary, UiKit.SANS);
        probeMsg.setPadding(dp(act, 8), 0, 0, 0);
        probeRow.addView(probeMsg, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        box.addView(probeRow, UiKit.lpMatchWrap(act, 12, 0));

        TextView preview = UiKit.text(act, "", 11.5f, p.textSecondary, Typeface.MONOSPACE);
        preview.setBackground(UiKit.roundRect(act, p.bg, 10f));
        preview.setPadding(dp(act, 10), dp(act, 8), dp(act, 10), dp(act, 8));
        preview.setVisibility(View.GONE);
        box.addView(preview, UiKit.lpMatchWrap(act, 8, 0));

        CheckBox wlCb = new CheckBox(act);
        wlCb.setText(I18n.t(S.store_wl_checkbox));
        wlCb.setTextColor(p.textPrimary);
        wlCb.setTextSize(13.5f);
        wlCb.setChecked(host.isWhitelisted(row.attr));
        box.addView(wlCb, UiKit.lpMatchWrap(act, 10, 0));

        ScrollView sv = UiKit.cappedScrollView(act, 0.6f);
        sv.addView(box);

        final HttpClient.CancelToken[] probeTok = { null };
        final NixStoreLogic.DryRunPlan[] curPlan = { null };
        final boolean[] curOronixGlue = { false };
        final boolean[] curAllowUnfree = { false };
        final NixStoreLogic.InstalledPkg existing = explicitExisting != null ? explicitExisting : host.findInstalled(row.attr);

        UiKit.StyledDialog sd = UiKit.styledDialog(act, p, row.attr, sv);
        sd.addSecondaryAction(p, I18n.t(S.common_close), sd::dismiss);
        final Runnable[] onNeuClick = { null };
        final Runnable[] onPosClick = { null };
        LinearLayout neuBtn = sd.addSecondaryAction(p, I18n.t(S.store_reprobe), () -> {
            if (onNeuClick[0] != null) onNeuClick[0].run();
        });
        LinearLayout posBtn = sd.addPrimaryAction(p, I18n.t(S.common_install), () -> {
            if (onPosClick[0] != null) onPosClick[0].run();
        });
        setBtnState(posBtn, I18n.t(S.common_install), false);
        sd.show();

        if (!fhsBase.isEmpty() && fhsAltBtn[0] != null && targetState != null && !targetState.rev.isEmpty()) {
            Context app = act.getApplicationContext();
            String sys = NixStoreRepo.currentSystem();
            AsyncActionRunner.runBackground(() -> {
                if (sys == null) return;
                File idx = NixStoreRepo.indexFile(app, sid, targetState.rev, sys);
                if (idx == null || !idx.isFile()) return;
                try (InputStream in = new FileInputStream(idx)) {
                    NixStoreLogic.PkgRow alt = NixStoreLogic.lookupAttrsInIndex(
                        in, Collections.singleton(fhsBase)).get(fhsBase);
                    if (alt == null) return;
                    main.post(() -> {
                        if (!sd.isShowing() || !act.isAlive()) return;
                        fhsAltBtn[0].setVisibility(View.VISIBLE);
                        fhsAltBtn[0].setOnClickListener(v -> {
                            sd.dismiss();
                            showPackageDialog(host, targetSpec, targetState, alt, null, "", false);
                        });
                    });
                } catch (Throwable ignored) {}
            });
        }

        Runnable syncButtons = () -> {
            NixStoreLogic.DryRunPlan plan = curPlan[0];
            boolean inWl = host.isWhitelisted(row.attr);
            boolean isOronixGlue = curOronixGlue[0];
            preview.setVisibility(View.GONE);
            if (plan == null) {
                probeMsg.setPadding(dp(act, 8), 0, 0, 0);
                setBtnState(posBtn, I18n.t(S.common_install), false);
                neuBtn.setVisibility(View.GONE);
                return;
            }
            pb.setVisibility(View.GONE);
            probeMsg.setPadding(0, 0, 0, 0);
            neuBtn.setVisibility(View.VISIBLE);
            String skippedNote = plan.skippedCaches.isEmpty() ? ""
                : ("\n" + I18n.t(S.store_skipped_caches, TextUtils.join(", ", plan.skippedCaches)));
            NixStoreLogic.SourceState effState = curState[0];
            boolean sameRev = existing != null && existing.isManaged() && effState != null
                && sid.equals(existing.sourceId)
                && ((!effState.rev.isEmpty() && effState.rev.equals(existing.rev))
                    || (!effState.storePath.isEmpty()
                        && effState.storePath.equals(existing.immutableSourceStorePath())));
            if (plan.unfreeBlocked) {
                probeMsg.setTextColor(p.danger);
                probeMsg.setText(I18n.t(S.store_probe_unfree_blocked));
                setBtnState(posBtn, I18n.t(S.store_need_unfree_btn), false);
                setBtnText(neuBtn, I18n.t(S.store_allow_unfree_probe));
            } else if (!plan.error.isEmpty()) {
                probeMsg.setTextColor(p.danger);
                probeMsg.setText(I18n.t(S.store_probe_failed, plan.error) + skippedNote);
                if (plan.exitCode == 137) {
                    setBtnState(posBtn, I18n.t(S.rel_btn_diagnose_fix), true);
                } else {
                    setBtnState(posBtn, I18n.t(S.store_cannot_install), false);
                }
                setBtnText(neuBtn, I18n.t(S.store_reprobe));
            } else if (plan.isCacheHit()) {
                probeMsg.setTextColor(p.greenPillText);
                String fb = plan.usedFallback ? I18n.t(S.store_fallback_cache_suffix) : "";
                if (plan.isAlreadyInStore()) {
                    probeMsg.setText(I18n.t(S.store_all_in_store));
                } else {
                    String sz = plan.fetchSummary.isEmpty() ? "" : (": " + plan.fetchSummary);
                    int fn = plan.toFetch.size();
                    probeMsg.setText(I18n.p(S.store_cache_hit_fetch_one, S.store_cache_hit_fetch_other, fn, fn, sz, fb) + skippedNote);
                }
                if (sameRev && plan.isAlreadyInStore()) {
                    setBtnState(posBtn, I18n.t(S.store_tab_installed), false);
                } else if (existing != null) {
                    boolean forward = !isSwitch && effState != null && effState.historyIndexOf(existing.rev) >= 0;
                    setBtnState(posBtn, I18n.t(isSwitch ? S.store_switch_install : (forward ? S.store_update_install : S.store_switch_or_update)), true);
                } else {
                    setBtnState(posBtn, I18n.t(plan.isAlreadyInStore() ? S.store_install_cached : S.common_install), true);
                }
                setBtnText(neuBtn, I18n.t(existing != null ? S.common_uninstall : S.store_reprobe));
            } else if (isOronixGlue) {
                probeMsg.setTextColor(p.greenPillText);
                int bn = plan.toBuild.size();
                int fn = plan.toFetch.size();
                String sz = fn == 0 ? I18n.t(S.tapply_in_shared_store_nodl)
                    : (plan.fetchSummary.isEmpty()
                        ? I18n.p(S.tapply_fetch_items_one, S.tapply_fetch_items_other, fn, fn)
                        : plan.fetchSummary);
                String fb = plan.usedFallback ? I18n.t(S.store_fallback_cache_suffix) : "";
                probeMsg.setText(I18n.p(S.tapply_local_glue_note_one, S.tapply_local_glue_note_other, bn, bn, sz) + fb + skippedNote);
                preview.setText(formatBuildPreview(plan.toBuild));
                preview.setVisibility(View.VISIBLE);
                if (existing != null) {
                    boolean forward = !isSwitch && effState != null && effState.historyIndexOf(existing.rev) >= 0;
                    setBtnState(posBtn, I18n.t(isSwitch ? S.store_switch_install : (forward ? S.store_update_install : S.store_switch_or_update)), true);
                } else {
                    setBtnState(posBtn, I18n.t(S.common_install), true);
                }
                setBtnText(neuBtn, I18n.t(existing != null ? S.common_uninstall : S.store_reprobe));
            } else if (plan.truncated) {
                probeMsg.setTextColor(p.danger);
                int fn = plan.toFetch.size();
                String szPart = plan.fetchSummary.isEmpty() ? "" : (" (" + plan.fetchSummary + ")");
                String fetchPart = fn == 0 ? ""
                    : I18n.p(S.store_also_fetch_one, S.store_also_fetch_other, fn, fn, szPart);
                int bn = Math.max(plan.declaredBuildCount, Math.max(1, plan.toBuild.size()));
                probeMsg.setText(I18n.p(S.store_cache_miss_blocked_one, S.store_cache_miss_blocked_other, bn, bn, fetchPart) + skippedNote);
                setBtnState(posBtn, I18n.t(S.store_cannot_install), false);
                setBtnText(neuBtn, I18n.t(S.store_reprobe));
            } else {
                probeMsg.setTextColor(p.danger);
                int fn = plan.toFetch.size();
                String szPart = plan.fetchSummary.isEmpty() ? "" : (" (" + plan.fetchSummary + ")");
                String fetchPart = fn == 0 ? ""
                    : I18n.p(S.store_also_fetch_one, S.store_also_fetch_other, fn, fn, szPart);
                int bn = plan.toBuild.size();
                String missMsg = inWl
                    ? I18n.p(S.store_cache_miss_wl_one, S.store_cache_miss_wl_other, bn, bn, fetchPart)
                    : I18n.p(S.store_cache_miss_blocked_one, S.store_cache_miss_blocked_other, bn, bn, fetchPart);
                probeMsg.setText(missMsg + skippedNote);
                preview.setText(formatBuildPreview(plan.toBuild));
                preview.setVisibility(View.VISIBLE);
                setBtnState(posBtn, inWl ? I18n.t(S.store_local_build_n, plan.toBuild.size()) : I18n.t(S.store_needs_local_build), inWl);
                setBtnText(neuBtn, I18n.t(S.store_reprobe));
            }
        };

        Consumer<Boolean> startProbe = allowUnfree -> {
            if (probeTok[0] != null) probeTok[0].cancel();
            HttpClient.CancelToken tok = new HttpClient.CancelToken();
            probeTok[0] = tok;
            curPlan[0] = null;
            curOronixGlue[0] = false;
            curAllowUnfree[0] = allowUnfree;
            pb.setVisibility(View.VISIBLE);
            probeMsg.setTextColor(p.textSecondary);
            probeMsg.setText(I18n.t(allowUnfree ? S.store_probing_unfree : S.store_probing));
            syncButtons.run();
            Context app = act.getApplicationContext();
            NixStoreLogic.SourceState initialState = curState[0];
            AsyncActionRunner.runBackground(() -> {
                try {
                    Consumer<String> onProbeLine = msg -> main.post(() -> {
                        if (sd.isShowing() && probeTok[0] == tok && curPlan[0] == null) probeMsg.setText(msg);
                    });
                    NixStoreLogic.SourceState effState = initialState;
                    if ((overrideFlakeRef == null || overrideFlakeRef.isEmpty())
                            && targetSpec != null && targetSpec.isFlake()
                            && !NixStoreRepo.isSourceStorePresent(app, effState)) {
                        effState = NixStoreRepo.ensureFlakeSourceFetched(
                            app, host.instance(), targetSpec, tok, onProbeLine);
                        NixStoreLogic.SourceState fetchedState = effState;
                        main.post(() -> {
                            if (!sd.isShowing() || probeTok[0] != tok) return;
                            curState[0] = fetchedState;
                            metaTv.setText(formatPkgMeta(row, sid, fetchedState));
                        });
                    }
                    NixStoreLogic.DryRunPlan plan = NixStoreRepo.probePackage(
                        app, host.instance(), targetSpec, effState, overrideFlakeRef, row.attr, allowUnfree, tok,
                        onProbeLine);
                    boolean verifiedGlue = NixStoreRepo.canBuildVerifiedOronixGlue(targetSpec, row.attr, plan);
                    NixStoreLogic.SourceState finalState = effState;
                    main.post(() -> {
                        if (!sd.isShowing() || probeTok[0] != tok) return;
                        curState[0] = finalState;
                        curPlan[0] = plan;
                        curOronixGlue[0] = verifiedGlue;
                        syncButtons.run();
                    });
                } catch (HttpClient.CancelledException ignored) {
                } catch (Throwable t) {
                    main.post(() -> {
                        if (!sd.isShowing() || probeTok[0] != tok) return;
                        curPlan[0] = new NixStoreLogic.DryRunPlan(
                            Collections.emptyList(), Collections.emptyList(), Collections.emptyList(),
                            "", false, t.getMessage(), false);
                        curOronixGlue[0] = false;
                        syncButtons.run();
                    });
                }
            });
        };

        wlCb.setOnCheckedChangeListener((b, checked) -> {
            host.setWhitelisted(row.attr, checked);
            syncButtons.run();
        });

        onPosClick[0] = () -> {
            NixStoreLogic.DryRunPlan plan = curPlan[0];
            if (plan == null) return;
            if (!plan.error.isEmpty() && plan.exitCode == 137) {
                ReliabilityMonitor.Incident inc = ReliabilityMonitor.findRecentIncident(host.instanceId(), 60_000L);
                if (inc != null) {
                    ReliabilityUi.showSigkillDialog(act, p, inc);
                } else {
                    act.startActivity(SettingsSectionActivity.intent(act, SettingsSectionActivity.SECTION_RELIABILITY));
                }
                return;
            }
            if (plan.isCacheHit()) {
                sd.dismiss();
                startInstall(host, targetSpec, curState[0], overrideFlakeRef, row.attr, row.version,
                    false, false, null, curAllowUnfree[0], false, !plan.skippedCaches.isEmpty());
            } else if (curOronixGlue[0]) {
                sd.dismiss();
                startInstall(host, targetSpec, curState[0], overrideFlakeRef, row.attr, row.version,
                    true, true, plan.toFetch, curAllowUnfree[0], false, !plan.skippedCaches.isEmpty());
            } else if (!plan.truncated && !plan.toBuild.isEmpty() && host.isWhitelisted(row.attr)) {
                confirmLocalBuild(host, targetSpec, curState[0], overrideFlakeRef, row.attr, row.version,
                    plan, curAllowUnfree[0], sd);
            }
        };

        onNeuClick[0] = () -> {
            NixStoreLogic.DryRunPlan plan = curPlan[0];
            if (plan != null && plan.unfreeBlocked) {
                startProbe.accept(true);
            } else if (plan != null && (plan.isCacheHit() || curOronixGlue[0]) && existing != null) {
                sd.dismiss();
                host.confirmRemove(existing);
            } else {
                startProbe.accept(curAllowUnfree[0]);
            }
        };

        sd.dialog.setOnDismissListener(d -> {
            if (probeTok[0] != null) probeTok[0].cancel();
        });

        if (row.unfree && !host.isWhitelisted(row.attr)) {
            curPlan[0] = new NixStoreLogic.DryRunPlan(
                Collections.emptyList(), Collections.emptyList(), Collections.emptyList(),
                "", true, "", false);
            syncButtons.run();
        } else {
            startProbe.accept(row.unfree || host.isWhitelisted(row.attr));
        }
    }

    private static void confirmLocalBuild(Host host, NixStoreLogic.SourceSpec targetSpec, NixStoreLogic.SourceState targetState,
                                          String overrideFlakeRef, String attr, String version,
                                          NixStoreLogic.DryRunPlan plan, boolean allowUnfree, UiKit.StyledDialog parentDlg) {
        StoreActivity act = host.activity();
        UiKit.Palette p = host.palette();
        LinearLayout box = new LinearLayout(act);
        box.setOrientation(LinearLayout.VERTICAL);

        int bn = plan.toBuild.size();
        int fn = plan.toFetch.size();
        String szPart = plan.fetchSummary.isEmpty() ? "" : (" (" + plan.fetchSummary + ")");
        String fetchPart = fn == 0 ? ""
            : I18n.p(S.store_build_confirm_fetch_one, S.store_build_confirm_fetch_other, fn, fn, szPart);
        StringBuilder hsb = new StringBuilder();
        hsb.append(I18n.p(S.store_build_confirm_base_one, S.store_build_confirm_base_other, bn, bn, fetchPart));
        if (allowUnfree) hsb.append('\n').append(I18n.t(S.store_build_confirm_unfree));
        if (!plan.skippedCaches.isEmpty()) {
            hsb.append('\n').append(I18n.t(S.store_build_confirm_skipped, TextUtils.join(", ", plan.skippedCaches)));
        }
        hsb.append('\n').append(I18n.t(S.store_build_confirm_caution));
        box.addView(UiKit.text(act, hsb.toString(), 13f, p.textSecondary, UiKit.SANS));

        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < plan.toBuild.size(); i++) {
            if (i > 0) sb.append('\n');
            sb.append(i + 1).append(". ").append(NixStoreLogic.drvDisplayName(plan.toBuild.get(i)));
        }
        TextView listTv = UiKit.text(act, sb.toString(), 11.5f, p.textPrimary, Typeface.MONOSPACE);
        listTv.setPadding(dp(act, 10), dp(act, 8), dp(act, 10), dp(act, 8));
        ScrollView sv = new ScrollView(act);
        sv.setBackground(UiKit.roundRect(act, p.bg, 10f));
        sv.addView(listTv);
        int listH = plan.toBuild.size() <= 8 ? ViewGroup.LayoutParams.WRAP_CONTENT : dp(act, 240);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, listH);
        slp.topMargin = dp(act, 10);
        box.addView(sv, slp);

        UiKit.StyledDialog sd = UiKit.styledDialog(act, p, I18n.t(S.store_build_confirm_title, attr), box);
        sd.addSecondaryAction(p, I18n.t(S.common_cancel), sd::dismiss);
        sd.addPrimaryAction(p, I18n.t(S.store_build_confirm_btn), () -> {
            sd.dismiss();
            if (parentDlg.isShowing()) parentDlg.dismiss();
            startInstall(host, targetSpec, targetState, overrideFlakeRef, attr, version,
                true, false, null, allowUnfree, false, false);
        });
        sd.show();
    }

    private static void startInstall(Host host, NixStoreLogic.SourceSpec targetSpec, NixStoreLogic.SourceState targetState,
                                     String overrideFlakeRef, String attr, String version, boolean allowLocalBuild,
                                     boolean localGlueOffline, List<String> preFetchPaths,
                                     boolean allowUnfree, boolean primaryOnly, boolean allowFallback) {
        startInstall(host, targetSpec, targetState, overrideFlakeRef, attr, version,
            allowLocalBuild, localGlueOffline, preFetchPaths, allowUnfree, primaryOnly, allowFallback, null);
    }

    private static void startInstall(Host host, NixStoreLogic.SourceSpec targetSpec, NixStoreLogic.SourceState targetState,
                                     String overrideFlakeRef, String attr, String version, boolean allowLocalBuild,
                                     boolean localGlueOffline, List<String> preFetchPaths,
                                     boolean allowUnfree, boolean primaryOnly, boolean allowFallback,
                                     Integer profilePriority) {
        StoreActivity act = host.activity();
        String title = I18n.t(allowLocalBuild && !localGlueOffline ? S.store_op_build_install : S.store_op_install, attr);
        host.runCancellableOp(title, true, (cancel, onStatus) ->
            NixStoreRepo.installPackage(act.getApplicationContext(), host.instance(), targetSpec, targetState,
                overrideFlakeRef, attr, version, allowLocalBuild, localGlueOffline, preFetchPaths,
                allowUnfree, primaryOnly, allowFallback, profilePriority, cancel, onStatus),
            entry -> {
                int dn = entry.desktopKeys.size();
                String note = dn == 0 ? "" : I18n.p(S.store_installed_apps_added_one, S.store_installed_apps_added_other, dn, dn);
                Toast.makeText(act, I18n.t(S.store_installed_toast, entry.attr, note), Toast.LENGTH_SHORT).show();
                host.reloadStateAsync();
            },
            err -> {
                if (err instanceof NixStoreRepo.ProfileConflictException) {
                    showProfileConflictDialog(host, attr, (NixStoreRepo.ProfileConflictException) err, prio ->
                        startInstall(host, targetSpec, targetState, overrideFlakeRef, attr, version,
                            allowLocalBuild, localGlueOffline, preFetchPaths, allowUnfree, primaryOnly,
                            allowFallback, prio));
                } else {
                    AsyncActionRunner.showError(act, host.palette(), I18n.t(S.turnip_op_failed), err);
                }
            });
    }

    private static void showProfileConflictDialog(Host host, String targetName,
                                                  NixStoreRepo.ProfileConflictException ex,
                                                  Consumer<Integer> onRetryWithPriority) {
        StoreActivity act = host.activity();
        if (!act.isAlive()) return;
        UiKit.Palette p = host.palette();
        NixCommonLogic.ProfileConflict c = ex.conflict;
        String existingName = !ex.existingDisplayName.isEmpty() ? ex.existingDisplayName : I18n.t(S.store_info_external);

        LinearLayout box = new LinearLayout(act);
        box.setOrientation(LinearLayout.VERTICAL);

        TextView msgTv = UiKit.text(act, I18n.t(S.store_conflict_msg, targetName, existingName),
            13.5f, p.textSecondary, UiKit.SANS);
        msgTv.setLineSpacing(dp(act, 2), 1f);
        box.addView(msgTv);

        StringBuilder detail = new StringBuilder();
        String file = c != null ? c.displayFile() : "";
        if (!file.isEmpty()) {
            detail.append(I18n.t(S.store_conflict_detail_file, file));
        }
        String existingDetail = existingName;
        if (c != null && !c.existingPkgName.isEmpty() && !c.existingPkgName.equals(existingName)) {
            existingDetail += " (" + c.existingPkgName + ")";
        }
        if (c != null && c.hasConflictPriority) {
            existingDetail += " [priority " + c.conflictPriority + "]";
        }
        if (detail.length() > 0) detail.append('\n');
        detail.append(I18n.t(S.store_conflict_detail_existing, existingDetail));
        String newDetail = (c != null && !c.newPkgName.isEmpty()) ? c.newPkgName : targetName;
        detail.append('\n').append(I18n.t(S.store_conflict_detail_new, newDetail));

        TextView detailTv = UiKit.text(act, detail.toString(), 11.5f, p.textPrimary, Typeface.MONOSPACE);
        detailTv.setBackground(UiKit.roundRect(act, p.bg, 10f));
        detailTv.setPadding(dp(act, 10), dp(act, 8), dp(act, 10), dp(act, 8));
        box.addView(detailTv, UiKit.lpMatchWrap(act, 10, 4));

        final UiKit.StyledDialog[] dlgRef = { null };
        box.addView(buildDialogActionRow(act, p,
            I18n.t(S.store_conflict_prefer_new_title, targetName, ex.preferNewPriority),
            I18n.t(S.store_conflict_prefer_new_sub, targetName, existingName),
            true, v -> {
                if (dlgRef[0] != null) dlgRef[0].dismiss();
                onRetryWithPriority.accept(ex.preferNewPriority);
            }));
        box.addView(buildDialogActionRow(act, p,
            I18n.t(S.store_conflict_prefer_existing_title, existingName, ex.preferExistingPriority),
            I18n.t(S.store_conflict_prefer_existing_sub, existingName, targetName),
            true, v -> {
                if (dlgRef[0] != null) dlgRef[0].dismiss();
                onRetryWithPriority.accept(ex.preferExistingPriority);
            }));
        if (ex.existingInstalledPkg != null) {
            box.addView(buildDialogActionRow(act, p,
                I18n.t(S.store_conflict_uninstall_existing_title, existingName),
                I18n.t(S.store_conflict_uninstall_existing_sub, targetName),
                true, v -> {
                    if (dlgRef[0] != null) dlgRef[0].dismiss();
                    host.confirmRemove(ex.existingInstalledPkg);
                }));
        }

        ScrollView sv = UiKit.cappedScrollView(act, 0.62f);
        sv.addView(box);
        UiKit.StyledDialog sd = UiKit.styledDialog(act, p, I18n.t(S.store_conflict_title, targetName), sv);
        dlgRef[0] = sd;
        sd.addPrimaryAction(p, I18n.t(S.common_cancel), sd::dismiss);
        sd.show();
    }

    /* ======================== INSTALLED INFO & PACKAGE HISTORY ======================== */

    static void showInstalledInfo(Host host, NixStoreLogic.InstalledPkg pkg) {
        StoreActivity act = host.activity();
        UiKit.Palette p = host.palette();
        NixStoreRepo.UpdateInfo upd = host.findUpdate(pkg.profileKey);
        List<NixStoreLogic.PkgVersion> hist = host.findHistory(pkg.profileKey);

        StringBuilder sb = new StringBuilder();
        sb.append(I18n.t(S.store_info_attr, pkg.displayTitle())).append('\n');
        sb.append(I18n.t(S.store_info_source,
            pkg.isManaged() ? (pkg.sourceId + " @ " + NixStoreLogic.shortRev(pkg.rev)) : I18n.t(S.store_info_external))).append('\n');
        if (!pkg.version.isEmpty()) sb.append(I18n.t(S.store_info_version, pkg.version)).append('\n');
        if (upd != null) {
            String curSrcVal = upd.state.shortRev() + (!upd.row.version.isEmpty() ? (" (" + upd.row.version + ")") : "");
            sb.append(I18n.t(S.store_info_cur_source, curSrcVal)).append('\n');
        }
        if (!pkg.profileKey.isEmpty()) sb.append(I18n.t(S.store_info_profile_key, pkg.profileKey)).append('\n');
        if (pkg.priority != NixStoreLogic.DEFAULT_PROFILE_PRIORITY) {
            sb.append(I18n.t(S.store_info_priority, pkg.priority)).append('\n');
        }
        if (!pkg.storePath.isEmpty()) sb.append(I18n.t(S.store_info_store_path, pkg.storePath)).append('\n');
        if (!pkg.desktopKeys.isEmpty()) {
            sb.append(I18n.t(S.store_info_desktop_entries, TextUtils.join(", ", pkg.desktopKeys)));
        }

        LinearLayout box = new LinearLayout(act);
        box.setOrientation(LinearLayout.VERTICAL);
        TextView infoTv = UiKit.text(act, sb.toString().trim(), 13f, p.textSecondary, UiKit.SANS);
        infoTv.setLineSpacing(dp(act, 2), 1f);
        infoTv.setPadding(0, 0, 0, dp(act, 8));
        box.addView(infoTv);

        final UiKit.StyledDialog[] dlgRef = { null };
        if (upd != null) {
            String title = !upd.sameVersion
                ? I18n.t(upd.isForward ? S.store_update_to : S.store_switch_to, upd.row.version)
                : I18n.t(S.store_check_switch_cur, upd.state.shortRev());
            String sub = upd.sameVersion ? I18n.t(S.store_same_ver_rev_changed)
                : I18n.t(S.store_info_source, upd.spec.name + " @ " + upd.state.shortRev());
            box.addView(buildDialogActionRow(act, p, title, sub, true, v -> {
                if (dlgRef[0] != null) dlgRef[0].dismiss();
                showPackageDialog(host, upd.spec, upd.state, upd.row, pkg, "", !upd.isForward);
            }));
        }
        if (hist != null && !hist.isEmpty()) {
            box.addView(buildDialogActionRow(act, p, I18n.t(S.store_pkg_history_row, hist.size()),
                I18n.t(S.store_pkg_history_row_sub), true, v -> {
                    if (dlgRef[0] != null) dlgRef[0].dismiss();
                    showPkgHistoryDialog(host, pkg, hist);
                }));
        }

        ScrollView sv = UiKit.cappedScrollView(act, 0.6f);
        sv.addView(box);
        UiKit.StyledDialog sd = UiKit.styledDialog(act, p, pkg.displayTitle(), sv);
        dlgRef[0] = sd;
        sd.addDangerAction(p, I18n.t(S.common_uninstall), () -> {
            sd.dismiss();
            host.confirmRemove(pkg);
        });
        sd.addPrimaryAction(p, I18n.t(S.common_close), sd::dismiss);
        sd.show();
    }

    private static void showPkgHistoryDialog(Host host, NixStoreLogic.InstalledPkg pkg,
                                             List<NixStoreLogic.PkgVersion> hist) {
        StoreActivity act = host.activity();
        UiKit.Palette p = host.palette();
        LinearLayout box = new LinearLayout(act);
        box.setOrientation(LinearLayout.VERTICAL);

        String curVer = !pkg.version.isEmpty() ? pkg.version : NixStoreLogic.storePathDisplayName(pkg.storePath);
        String curLine = I18n.t(S.store_cur_ver_prefix, curVer + (pkg.rev.isEmpty() ? "" : (" (" + NixStoreLogic.shortRev(pkg.rev) + ")")));
        box.addView(UiKit.text(act, curLine, 13f, p.textPrimary, UiKit.SANS_MED));
        TextView hint = UiKit.text(act, I18n.t(S.store_pkg_history_hint), 12f, p.textSecondary, UiKit.SANS);
        hint.setPadding(0, dp(act, 4), 0, dp(act, 10));
        box.addView(hint);

        final UiKit.StyledDialog[] dlgRef = { null };
        for (NixStoreLogic.PkgVersion h : hist) {
            boolean local = NixStoreRepo.isLocalStorePathPresent(act, h.storePath);
            boolean remote = !local && h.isRemoteRefetchable();
            String status = I18n.t(local ? S.store_avail_local_rollback
                : (remote ? S.store_avail_remote_check : S.store_avail_none_rollback));
            StringBuilder sub = new StringBuilder();
            if (!h.rev.isEmpty()) sub.append(NixStoreLogic.shortRev(h.rev)).append(" · ");
            String t = formatShortTime(h.installedAtMs);
            if (!t.isEmpty()) sub.append(t).append(" · ");
            sub.append(status);
            box.addView(buildDialogActionRow(act, p, h.displayVersion(), sub.toString(), local || remote, v -> {
                if (!local && !remote) {
                    Toast.makeText(act, I18n.t(S.store_err_gc_pkg), Toast.LENGTH_LONG).show();
                    return;
                }
                if (dlgRef[0] != null) dlgRef[0].dismiss();
                if (local) {
                    UiKit.styledConfirmDialog(act, p, I18n.t(S.store_rollback_title, h.displayVersion()),
                        I18n.t(S.store_rollback_msg, pkg.displayTitle()), I18n.t(S.store_rollback_btn), false,
                        () -> startRollback(host, pkg, h, null));
                } else {
                    String sid = !h.sourceId.isEmpty() ? h.sourceId : "flake";
                    NixStoreLogic.SourceSpec spec = NixStoreRepo.findSource(act, sid);
                    if (!spec.isFlake() || !sid.equals(spec.id)) {
                        spec = new NixStoreLogic.SourceSpec(sid, sid, NixStoreLogic.SOURCE_TYPE_FLAKE,
                            h.lockedUrl, "", "", "", false);
                    }
                    NixStoreLogic.SourceState st = new NixStoreLogic.SourceState(
                        h.sourceId, h.rev, "", "", h.lockedUrl, h.installedAtMs, Collections.emptyList());
                    NixStoreLogic.PkgRow row = new NixStoreLogic.PkgRow(h.attr, h.attr, h.version, h.unfree, "");
                    showPackageDialog(host, spec, st, row, pkg, h.lockedUrl, true);
                }
            }));
        }

        ScrollView sv = UiKit.cappedScrollView(act, 0.6f);
        sv.addView(box);
        UiKit.StyledDialog sd = UiKit.styledDialog(act, p, I18n.t(S.store_source_history_title, pkg.displayTitle()), sv);
        dlgRef[0] = sd;
        sd.addPrimaryAction(p, I18n.t(S.common_close), sd::dismiss);
        sd.show();
    }

    private static void startRollback(Host host, NixStoreLogic.InstalledPkg pkg,
                                      NixStoreLogic.PkgVersion target, Integer profilePriority) {
        StoreActivity act = host.activity();
        host.runCancellableOp(I18n.t(S.store_op_rollback, pkg.displayTitle()), true,
            (cancel, onStatus) -> NixStoreRepo.restoreLocalPackage(
                act.getApplicationContext(), host.instance(), pkg, target, profilePriority, cancel, onStatus),
            entry -> {
                Toast.makeText(act, I18n.t(S.store_rolled_back, target.displayVersion()), Toast.LENGTH_SHORT).show();
                host.reloadStateAsync();
            },
            err -> {
                if (err instanceof NixStoreRepo.ProfileConflictException) {
                    showProfileConflictDialog(host, pkg.displayTitle(),
                        (NixStoreRepo.ProfileConflictException) err,
                        prio -> startRollback(host, pkg, target, prio));
                } else {
                    AsyncActionRunner.showError(act, host.palette(), I18n.t(S.turnip_op_failed), err);
                }
            });
    }

    /* ======================== HELPERS ======================== */

    private static String formatPkgMeta(NixStoreLogic.PkgRow row, String sid, NixStoreLogic.SourceState st) {
        return (row.pname.isEmpty() ? row.attr : row.pname)
            + (row.version.isEmpty() ? "" : (" " + row.version))
            + " · " + sid + " @ " + (st != null ? st.shortRev() : I18n.t(S.nix_rev_unpinned))
            + (row.unfree ? I18n.t(S.store_unfree_tag) : "");
    }

    private static String formatBuildPreview(List<String> toBuild) {
        StringBuilder pv = new StringBuilder();
        int show = Math.min(5, toBuild.size());
        for (int i = 0; i < show; i++) {
            if (i > 0) pv.append('\n');
            pv.append("• ").append(NixStoreLogic.drvDisplayName(toBuild.get(i)));
        }
        if (toBuild.size() > show) pv.append('\n').append(I18n.t(S.store_more_items, toBuild.size() - show));
        return pv.toString();
    }

    private static void setBtnText(LinearLayout btn, String label) {
        TextView tv = (TextView) btn.getChildAt(btn.getChildCount() - 1);
        tv.setText(label);
    }

    private static void setBtnState(LinearLayout btn, String label, boolean enabled) {
        setBtnText(btn, label);
        btn.setEnabled(enabled);
        btn.setAlpha(enabled ? 1f : 0.45f);
    }

    private static LinearLayout buildDialogActionRow(Context ctx, UiKit.Palette p, String title,
                                                     String subtitle, boolean enabled, View.OnClickListener onClick) {
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBackground(UiKit.rippleRound(ctx, p.bg, p.surfacePressed, 12f));
        row.setPadding(dp(ctx, 12), dp(ctx, 10), dp(ctx, 8), dp(ctx, 10));
        row.setAlpha(enabled ? 1f : 0.55f);
        row.setClickable(true);
        row.setOnClickListener(onClick);
        LinearLayout col = new LinearLayout(ctx);
        col.setOrientation(LinearLayout.VERTICAL);
        TextView tv = UiKit.text(ctx, title, 13.5f, p.textPrimary, UiKit.SANS_MED);
        UiKit.ellipsizeSingle(tv);
        col.addView(tv);
        if (subtitle != null && !subtitle.isEmpty()) {
            TextView sv = UiKit.text(ctx, subtitle, 11.5f, p.textSecondary, UiKit.SANS);
            sv.setPadding(0, dp(ctx, 2), 0, 0);
            col.addView(sv);
        }
        row.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        if (enabled) row.addView(UiKit.chevron(ctx, p), UiKit.lpWrap(ctx, 6, 0, 0, 0));
        row.setLayoutParams(UiKit.lpMatchWrap(ctx, 6, 0));
        return row;
    }

    private static String formatShortTime(long ms) {
        if (ms <= 0L) return "";
        return new SimpleDateFormat("MM-dd HH:mm", Locale.US).format(new Date(ms));
    }

    private static int dp(Context ctx, float v) { return UiKit.dp(ctx, v); }
}
