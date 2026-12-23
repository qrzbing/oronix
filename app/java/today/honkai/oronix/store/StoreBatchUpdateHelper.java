package today.honkai.oronix.store;

import android.app.Activity;
import android.content.Context;
import android.graphics.Typeface;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import today.honkai.oronix.I18n;
import today.honkai.oronix.S;
import today.honkai.oronix.core.GuestCommandRunner;
import today.honkai.oronix.core.HttpClient;
import today.honkai.oronix.distro.AppCatalog;
import today.honkai.oronix.distro.FlakeAssetSync;
import today.honkai.oronix.distro.Instance;
import today.honkai.oronix.platform.ReliabilityMonitor;
import today.honkai.oronix.platform.ReliabilityUi;
import today.honkai.oronix.ui.UiKit;

/**
 * Batch "Update All (N)" workflow for {@link StoreActivity}'s Installed tab:
 * 1. Sequential cancellable dry-run preflight across candidate updates (preserving each package's
 *    sourceId & allowUnfree flag), classifying each as READY, ALREADY_CURRENT, LOCAL_BUILD (skipped), or ERROR.
 * 2. Confirmation dialog showing update count, estimated total download size, skipped items, and an
 *    optional "Include same-version rebuilds (M)" toggle (default OFF, probed on-demand).
 * 3. Sequential cancellable --max-jobs 0 updates (never stopping on a single package failure).
 * 4. Summary dialog with succeeded/failed/skipped blocks, SIGKILL diagnostics, and "Retry failed".
 */
final class StoreBatchUpdateHelper {
    private static final int STATUS_READY = 0;
    private static final int STATUS_ALREADY_CURRENT = 1;
    private static final int STATUS_LOCAL_BUILD = 2;
    private static final int STATUS_ERROR = 3;

    private static final class PreflightItem {
        final NixStoreLogic.UpdateCandidate cand;
        final NixStoreLogic.SourceState effState;
        final NixStoreLogic.DryRunPlan plan;
        final int status;
        final String note;
        final long downloadBytes;

        PreflightItem(NixStoreLogic.UpdateCandidate cand, NixStoreLogic.SourceState effState,
                      NixStoreLogic.DryRunPlan plan, int status, String note, long downloadBytes) {
            this.cand = cand;
            this.effState = effState != null ? effState : cand.state;
            this.plan = plan;
            this.status = status;
            this.note = note != null ? note : "";
            this.downloadBytes = downloadBytes;
        }
    }

    private static final class FailedUpdate {
        final PreflightItem item;
        final String error;
        final ReliabilityMonitor.Incident sigkillIncident;

        FailedUpdate(PreflightItem item, String error) {
            this(item, error, null);
        }

        FailedUpdate(PreflightItem item, String error, ReliabilityMonitor.Incident sigkillIncident) {
            this.item = item;
            this.error = (error != null && !error.isEmpty()) ? error : I18n.t(S.tapply_unknown_error);
            this.sigkillIncident = sigkillIncident;
        }
    }

    private static final class BatchSession {
        final NixStoreLogic.UpdateSummary summary;
        final boolean rebuildsOnlyMode;
        List<PreflightItem> forwardItems;
        List<PreflightItem> rebuildItems;
        boolean includeRebuilds;

        BatchSession(NixStoreLogic.UpdateSummary summary, boolean rebuildsOnlyMode) {
            this.summary = summary;
            this.rebuildsOnlyMode = rebuildsOnlyMode;
            this.includeRebuilds = rebuildsOnlyMode;
        }
    }

    private StoreBatchUpdateHelper() {}

    static void startBatchUpdate(Activity act, UiKit.Palette p, Instance inst,
                                 NixStoreLogic.UpdateSummary summary,
                                 boolean rebuildsOnlyMode, Runnable onFinished) {
        Runnable done = onFinished != null ? onFinished : () -> {};
        if (act == null || act.isFinishing() || act.isDestroyed() || inst == null || summary == null) {
            done.run();
            return;
        }
        List<NixStoreLogic.UpdateCandidate> initial = rebuildsOnlyMode
            ? summary.sameVersionRebuilds : summary.forwardUpgrades;
        if (initial.isEmpty()) {
            done.run();
            return;
        }

        BatchSession session = new BatchSession(summary, rebuildsOnlyMode);
        runPreflight(act, p, inst, initial, probed -> {
            if (rebuildsOnlyMode) {
                session.forwardItems = new ArrayList<>();
                session.rebuildItems = probed;
            } else {
                session.forwardItems = probed;
            }
            showConfirmDialog(act, p, inst, session, done);
        }, done);
    }

    /* ======================== STEP 1: SEQUENTIAL DRY-RUN PREFLIGHT ======================== */

    private static void runPreflight(Activity act, UiKit.Palette p, Instance inst,
                                     List<NixStoreLogic.UpdateCandidate> candidates,
                                     Consumer<List<PreflightItem>> onProbed,
                                     Runnable onAbort) {
        Context app = act.getApplicationContext();
        HttpClient.CancelToken cancel = new HttpClient.CancelToken();
        UiKit.ProgressDialog pd = UiKit.styledProgressDialog(act, p,
            I18n.t(S.store_batch_preflight_title), I18n.t(S.store_batch_preflight_checking), cancel::cancel);

        Thread worker = new Thread(() -> {
            try {
                FlakeAssetSync.syncRuntimeConfig(app, inst);
                Map<String, NixStoreLogic.SourceState> fetchedSources = new HashMap<>();
                Map<String, String> sourceFetchErrs = new HashMap<>();
                List<PreflightItem> items = new ArrayList<>(candidates.size());
                int total = candidates.size();

                for (int i = 0; i < total; i++) {
                    cancel.check();
                    NixStoreLogic.UpdateCandidate c = candidates.get(i);
                    int idx = i + 1;
                    int pct = Math.max(5, (i * 100) / total);
                    String title = c.pkg.displayTitle();
                    Consumer<String> onStepLine = line -> act.runOnUiThread(() -> {
                        if (!act.isFinishing() && !act.isDestroyed() && pd.isShowing()) {
                            pd.update(I18n.t(S.store_batch_preflight_step_line, idx, total, title, line), pct);
                        }
                    });
                    act.runOnUiThread(() -> {
                        if (!act.isFinishing() && !act.isDestroyed() && pd.isShowing()) {
                            pd.update(I18n.t(S.store_batch_preflight_step, idx, total, title), pct);
                        }
                    });

                    String prevErr = sourceFetchErrs.get(c.spec.id);
                    if (prevErr != null) {
                        items.add(new PreflightItem(c, c.state, null, STATUS_ERROR, prevErr, -1L));
                        continue;
                    }
                    try {
                        NixStoreLogic.SourceState effState = fetchedSources.get(c.spec.id);
                        if (effState == null) {
                            effState = c.state;
                            if (c.spec.isFlake() && !NixStoreRepo.isSourceStorePresent(app, effState)) {
                                try {
                                    effState = NixStoreRepo.ensureFlakeSourceFetched(app, inst, c.spec, cancel, onStepLine);
                                } catch (HttpClient.CancelledException ce) {
                                    throw ce;
                                } catch (Throwable fetchErr) {
                                    String errMsg = fetchErr.getMessage() != null ? fetchErr.getMessage() : fetchErr.toString();
                                    sourceFetchErrs.put(c.spec.id, errMsg);
                                    items.add(new PreflightItem(c, effState, null, STATUS_ERROR, errMsg, -1L));
                                    continue;
                                }
                            }
                            fetchedSources.put(c.spec.id, effState);
                        }
                        if (!effState.rev.isEmpty() && effState.rev.equals(c.pkg.rev)) {
                            items.add(new PreflightItem(c, effState, null, STATUS_ALREADY_CURRENT,
                                I18n.t(S.store_batch_note_current), 0L));
                            continue;
                        }
                        String flakeRef = NixStoreRepo.resolveFlakeRef(app, c.spec, effState);
                        if (flakeRef.isEmpty()) {
                            items.add(new PreflightItem(c, effState, null, STATUS_ERROR,
                                I18n.t(S.repo_err_source_not_imported), -1L));
                            continue;
                        }
                        NixStoreLogic.DryRunPlan plan = NixStoreRepo.probePackage(
                            app, inst, c.spec, effState, flakeRef, c.pkg.attr, c.pkg.unfree, cancel, onStepLine);
                        items.add(classifyPreflight(c, effState, plan));
                    } catch (HttpClient.CancelledException ce) {
                        throw ce;
                    } catch (Throwable t) {
                        items.add(new PreflightItem(c, c.state, null, STATUS_ERROR,
                            t.getMessage() != null ? t.getMessage() : t.toString(), -1L));
                    }
                }

                act.runOnUiThread(() -> {
                    pd.dismiss();
                    if (act.isFinishing() || act.isDestroyed()) {
                        onAbort.run();
                        return;
                    }
                    onProbed.accept(items);
                });
            } catch (HttpClient.CancelledException ignored) {
                act.runOnUiThread(() -> {
                    pd.dismiss();
                    if (!act.isFinishing() && !act.isDestroyed()) {
                        Toast.makeText(act, I18n.t(S.store_batch_preflight_cancelled), Toast.LENGTH_SHORT).show();
                    }
                    onAbort.run();
                });
            } catch (Throwable t) {
                act.runOnUiThread(() -> {
                    pd.dismiss();
                    if (!act.isFinishing() && !act.isDestroyed()) {
                        ReliabilityUi.showOperationErrorDialog(act, p,
                            I18n.t(S.store_batch_preflight_failed), t, onAbort);
                    } else {
                        onAbort.run();
                    }
                });
            }
        }, "StoreBatchPreflight");
        worker.setDaemon(true);
        worker.start();
    }

    private static PreflightItem classifyPreflight(NixStoreLogic.UpdateCandidate c,
                                                   NixStoreLogic.SourceState effState,
                                                   NixStoreLogic.DryRunPlan plan) {
        if (plan == null) {
            return new PreflightItem(c, effState, null, STATUS_ERROR, I18n.t(S.tapply_unknown_error), -1L);
        }
        if (plan.unfreeBlocked) {
            return new PreflightItem(c, effState, plan, STATUS_ERROR,
                I18n.t(S.store_batch_note_unfree_blocked), -1L);
        }
        if (!plan.error.isEmpty()) {
            return new PreflightItem(c, effState, plan, STATUS_ERROR, plan.error, -1L);
        }
        if (plan.truncated || !plan.toBuild.isEmpty()) {
            int bn = Math.max(plan.declaredBuildCount, Math.max(1, plan.toBuild.size()));
            return new PreflightItem(c, effState, plan, STATUS_LOCAL_BUILD,
                I18n.p(S.store_batch_note_local_build_one, S.store_batch_note_local_build_other, bn, bn), -1L);
        }
        if (!plan.isCacheHit()) {
            return new PreflightItem(c, effState, plan, STATUS_ERROR, I18n.t(S.tapply_unknown_error), -1L);
        }
        if (plan.isAlreadyInStore()) {
            if (c.sameVersion) {
                return new PreflightItem(c, effState, plan, STATUS_ALREADY_CURRENT,
                    I18n.t(S.store_batch_note_current), 0L);
            }
            return new PreflightItem(c, effState, plan, STATUS_READY,
                I18n.t(S.store_batch_note_cached), 0L);
        }
        long dlBytes = NixStoreLogic.parseFetchDownloadBytes(plan.fetchSummary);
        int fn = plan.toFetch.size();
        String fetchText = !plan.fetchSummary.isEmpty()
            ? plan.fetchSummary
            : I18n.p(S.tapply_fetch_items_one, S.tapply_fetch_items_other, fn, fn);
        return new PreflightItem(c, effState, plan, STATUS_READY, fetchText, dlBytes);
    }

    /* ======================== STEP 2: CONFIRMATION DIALOG ======================== */

    private static void showConfirmDialog(Activity act, UiKit.Palette p, Instance inst,
                                          BatchSession session, Runnable onFinished) {
        LinearLayout body = new LinearLayout(act);
        body.setOrientation(LinearLayout.VERTICAL);

        TextView metaTv = UiKit.text(act, "", 13f, p.textSecondary, UiKit.SANS);
        metaTv.setLineSpacing(dp(act, 2), 1f);
        body.addView(metaTv);

        LinearLayout listCard = UiKit.groupedCard(act, p);
        listCard.setBackground(UiKit.roundRect(act, p.bg, 14f));
        body.addView(listCard, UiKit.lpMatchWrap(act, 10, 0));

        final CheckBox rebuildCb;
        int rebuildCnt = session.summary.rebuildCount();
        if (!session.rebuildsOnlyMode && rebuildCnt > 0) {
            rebuildCb = new CheckBox(act);
            rebuildCb.setText(I18n.p(S.store_batch_include_rebuilds_cb_one,
                S.store_batch_include_rebuilds_cb_other, rebuildCnt, rebuildCnt));
            rebuildCb.setTextColor(p.textPrimary);
            rebuildCb.setTextSize(13f);
            rebuildCb.setChecked(session.includeRebuilds);
            body.addView(rebuildCb, UiKit.lpMatchWrap(act, 10, 0));
        } else {
            rebuildCb = null;
        }

        TextView guardNote = UiKit.text(act, I18n.t(S.store_batch_guard_note), 11.5f, p.textTertiary, UiKit.SANS);
        guardNote.setPadding(dp(act, 2), dp(act, 8), dp(act, 2), 0);
        body.addView(guardNote);

        ScrollView sv = UiKit.cappedScrollView(act, 0.56f);
        sv.addView(body);

        UiKit.StyledDialog sd = UiKit.styledDialog(act, p, I18n.t(S.store_batch_confirm_title), sv);
        sd.dialog.setCancelable(false);
        sd.addAction(I18n.t(S.common_cancel), p.surfaceMuted, p.textSecondary, p.surfacePressed, () -> {
            sd.dismiss();
            onFinished.run();
        });

        final LinearLayout[] startBtnRef = { null };
        Runnable refreshUi = () -> {
            List<PreflightItem> active = activeItems(session);
            int readyCnt = 0, currentCnt = 0, skipCnt = 0;
            long totalBytes = 0L;
            boolean hasBytes = false;
            boolean allCached = true;
            for (PreflightItem it : active) {
                if (it.status == STATUS_READY) {
                    readyCnt++;
                    if (it.downloadBytes > 0L) {
                        totalBytes += it.downloadBytes;
                        hasBytes = true;
                        allCached = false;
                    } else if (it.downloadBytes < 0L) {
                        allCached = false;
                    }
                } else if (it.status == STATUS_ALREADY_CURRENT) {
                    currentCnt++;
                } else {
                    skipCnt++;
                }
            }

            StringBuilder meta = new StringBuilder();
            meta.append(I18n.t(S.store_batch_meta_ready, readyCnt));
            if (readyCnt > 0) {
                if (hasBytes) {
                    meta.append(I18n.t(S.store_batch_meta_dl, NixStoreLogic.formatBinaryBytes(totalBytes)));
                } else if (allCached) {
                    meta.append(I18n.t(S.store_batch_meta_dl, I18n.t(S.store_batch_meta_dl_zero)));
                }
            }
            if (currentCnt > 0) meta.append(I18n.t(S.store_batch_meta_current, currentCnt));
            if (skipCnt > 0) meta.append(I18n.t(S.store_batch_meta_skipped, skipCnt));
            metaTv.setText(meta.toString());

            listCard.removeAllViews();
            for (int i = 0; i < active.size(); i++) {
                if (i > 0) listCard.addView(UiKit.hairline(act, p, 14));
                listCard.addView(buildPreflightRow(act, p, active.get(i)));
            }

            LinearLayout btn = startBtnRef[0];
            if (btn != null) {
                TextView tv = (TextView) btn.getChildAt(btn.getChildCount() - 1);
                if (readyCnt > 0) {
                    tv.setText(I18n.t(S.store_batch_start_btn_n, readyCnt));
                    btn.setEnabled(true);
                    btn.setAlpha(1f);
                } else {
                    tv.setText(I18n.t(S.store_batch_nothing_ready));
                    btn.setEnabled(false);
                    btn.setAlpha(0.5f);
                }
            }
        };

        startBtnRef[0] = sd.addAction(I18n.t(S.store_batch_nothing_ready),
            p.accentSoft, p.accentText, p.accentPressed, () -> {
                List<PreflightItem> active = activeItems(session);
                List<PreflightItem> toUpdate = new ArrayList<>();
                List<String> skipped = new ArrayList<>();
                for (PreflightItem it : active) {
                    if (it.status == STATUS_READY) {
                        toUpdate.add(it);
                    } else {
                        skipped.add(it.cand.pkg.displayTitle() + " — " + it.note);
                    }
                }
                sd.dismiss();
                if (toUpdate.isEmpty()) {
                    onFinished.run();
                    return;
                }
                executeBatchUpdates(act, p, inst, toUpdate, new ArrayList<>(), skipped, false, onFinished);
            });

        if (rebuildCb != null) {
            rebuildCb.setOnCheckedChangeListener((buttonView, checked) -> {
                if (checked && session.rebuildItems == null) {
                    sd.dismiss();
                    runPreflight(act, p, inst, session.summary.sameVersionRebuilds,
                        probed -> {
                            session.rebuildItems = probed;
                            session.includeRebuilds = true;
                            showConfirmDialog(act, p, inst, session, onFinished);
                        },
                        () -> {
                            session.includeRebuilds = false;
                            if (!act.isFinishing() && !act.isDestroyed()) {
                                showConfirmDialog(act, p, inst, session, onFinished);
                            } else {
                                onFinished.run();
                            }
                        });
                    return;
                }
                session.includeRebuilds = checked;
                refreshUi.run();
            });
        }

        refreshUi.run();
        sd.show();
    }

    private static List<PreflightItem> activeItems(BatchSession session) {
        List<PreflightItem> out = new ArrayList<>();
        if (session.forwardItems != null) out.addAll(session.forwardItems);
        if (session.includeRebuilds && session.rebuildItems != null) out.addAll(session.rebuildItems);
        return out;
    }

    private static LinearLayout buildPreflightRow(Activity act, UiKit.Palette p, PreflightItem it) {
        LinearLayout row = new LinearLayout(act);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setPadding(dp(act, 12), dp(act, 10), dp(act, 12), dp(act, 10));

        LinearLayout head = new LinearLayout(act);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        String verDelta = formatVersionDelta(it.cand);
        String title = it.cand.pkg.displayTitle() + (verDelta.isEmpty() ? "" : ("  " + verDelta));
        TextView titleTv = UiKit.text(act, title, 13f, p.textPrimary, Typeface.MONOSPACE);
        UiKit.ellipsizeSingle(titleTv);
        head.addView(titleTv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        String pillLbl;
        int pillBg, pillFg;
        if (it.status == STATUS_READY) {
            pillLbl = I18n.t(S.store_batch_pill_ready); pillBg = p.greenPill; pillFg = p.greenPillText;
        } else if (it.status == STATUS_ALREADY_CURRENT) {
            pillLbl = I18n.t(S.store_batch_pill_current); pillBg = p.surfaceMuted; pillFg = p.textSecondary;
        } else if (it.status == STATUS_LOCAL_BUILD) {
            pillLbl = I18n.t(S.store_batch_pill_local_build); pillBg = p.dangerSoft; pillFg = p.danger;
        } else {
            pillLbl = I18n.t(S.store_batch_pill_error); pillBg = p.dangerSoft; pillFg = p.danger;
        }
        head.addView(UiKit.pill(act, pillLbl, pillBg, pillFg, 0, 20, 10.5f, 999f), UiKit.lpWrap(act, 6, 0, 0, 0));
        row.addView(head);

        String srcPrefix = NixStoreLogic.DEFAULT_SOURCE_ID.equals(it.cand.spec.id)
            ? "" : ("[" + it.cand.spec.id + "] ");
        int subColor = (it.status == STATUS_ERROR || it.status == STATUS_LOCAL_BUILD)
            ? p.danger : p.textSecondary;
        TextView subTv = UiKit.text(act, srcPrefix + it.note, 12f, subColor, UiKit.SANS);
        subTv.setPadding(0, dp(act, 3), 0, 0);
        row.addView(subTv);
        return row;
    }

    private static String formatVersionDelta(NixStoreLogic.UpdateCandidate c) {
        if (c.sameVersion) return c.row.version.isEmpty() ? "" : c.row.version;
        String oldV = !c.pkg.version.isEmpty() ? c.pkg.version : "";
        String newV = !c.row.version.isEmpty() ? c.row.version : "";
        if (!oldV.isEmpty() && !newV.isEmpty()) return oldV + " → " + newV;
        if (!newV.isEmpty()) return "→ " + newV;
        return "";
    }

    /* ======================== STEP 3: SEQUENTIAL --MAX-JOBS 0 UPDATES ======================== */

    private static void executeBatchUpdates(Activity act, UiKit.Palette p, Instance inst,
                                            List<PreflightItem> queue, List<String> prevSucceeded,
                                            List<String> skipped, boolean reprobeBeforeInstall,
                                            Runnable onFinished) {
        Context app = act.getApplicationContext();
        HttpClient.CancelToken cancel = new HttpClient.CancelToken();
        int qSize = queue.size();
        UiKit.ProgressDialog pd = UiKit.styledProgressDialog(act, p,
            I18n.t(S.store_batch_running_title),
            I18n.p(S.store_batch_running_prep_one, S.store_batch_running_prep_other, qSize, qSize),
            cancel::cancel);

        Thread worker = new Thread(() -> {
            List<String> succeeded = new ArrayList<>(prevSucceeded);
            List<FailedUpdate> failed = new ArrayList<>();
            boolean cancelled = false;
            int total = queue.size();

            if (reprobeBeforeInstall) FlakeAssetSync.syncRuntimeConfig(app, inst);

            for (int i = 0; i < total; i++) {
                if (cancel.isCancelled()) {
                    cancelled = true;
                    for (int j = i; j < total; j++) {
                        failed.add(new FailedUpdate(queue.get(j), I18n.t(S.tapply_cancelled_reason)));
                    }
                    break;
                }
                PreflightItem it = queue.get(i);
                int idx = i + 1;
                int basePct = Math.max(5, (i * 100) / total);
                String title = it.cand.pkg.displayTitle();
                Consumer<String> onStepLine = line -> act.runOnUiThread(() -> {
                    if (!act.isFinishing() && !act.isDestroyed() && pd.isShowing()) {
                        pd.update(I18n.t(S.store_batch_running_step_line, idx, total, title, line), basePct);
                    }
                });
                act.runOnUiThread(() -> {
                    if (!act.isFinishing() && !act.isDestroyed() && pd.isShowing()) {
                        pd.update(I18n.t(reprobeBeforeInstall
                            ? S.store_batch_preflight_step : S.store_batch_running_step, idx, total, title), basePct);
                    }
                });

                try {
                    NixStoreLogic.SourceState effState = it.effState;
                    NixStoreLogic.DryRunPlan effPlan = it.plan;
                    String flakeRef = NixStoreRepo.resolveFlakeRef(app, it.cand.spec, effState);
                    if (flakeRef.isEmpty()) {
                        failed.add(new FailedUpdate(it, I18n.t(S.repo_err_source_not_imported)));
                        continue;
                    }

                    if (reprobeBeforeInstall) {
                        effPlan = NixStoreRepo.probePackage(app, inst, it.cand.spec, effState, flakeRef,
                            it.cand.pkg.attr, it.cand.pkg.unfree, cancel, onStepLine);
                        PreflightItem re = classifyPreflight(it.cand, effState, effPlan);
                        if (re.status == STATUS_ALREADY_CURRENT) {
                            skipped.add(title + " — " + re.note);
                            continue;
                        }
                        if (re.status != STATUS_READY) {
                            failed.add(new FailedUpdate(it, re.note));
                            continue;
                        }
                        act.runOnUiThread(() -> {
                            if (!act.isFinishing() && !act.isDestroyed() && pd.isShowing()) {
                                pd.update(I18n.t(S.store_batch_running_step, idx, total, title), basePct);
                            }
                        });
                    }

                    boolean allowFallback = effPlan != null && !effPlan.skippedCaches.isEmpty();
                    NixStoreRepo.installPackage(
                        app, inst, it.cand.spec, effState, flakeRef,
                        it.cand.pkg.attr, it.cand.row.version,
                        false /* strictly enforce --max-jobs 0 */,
                        false, null,
                        it.cand.pkg.unfree,
                        false /* never strip fallback substituters */,
                        allowFallback, cancel, onStepLine);
                    String verDelta = formatVersionDelta(it.cand);
                    succeeded.add(verDelta.isEmpty() ? title : (title + " (" + verDelta + ")"));
                } catch (HttpClient.CancelledException ce) {
                    cancelled = true;
                    for (int j = i; j < total; j++) {
                        failed.add(new FailedUpdate(queue.get(j), I18n.t(S.tapply_cancelled_reason)));
                    }
                    break;
                } catch (Throwable t) {
                    String err = t.getMessage() != null ? t.getMessage() : t.toString();
                    GuestCommandRunner.GuestCommandException gce = ReliabilityUi.findGuestCommandException(t);
                    ReliabilityMonitor.Incident sigInc = null;
                    if (gce != null && gce.exitCode == 137) {
                        sigInc = gce.incident != null ? gce.incident : ReliabilityMonitor.findRecentIncident(inst.id, 30_000L);
                    }
                    failed.add(new FailedUpdate(it, err, sigInc));
                }
            }

            AppCatalog.invalidate(inst.id);
            FlakeAssetSync.syncRuntimeConfig(app, inst);

            boolean wasCancelled = cancelled;
            act.runOnUiThread(() -> {
                pd.dismiss();
                if (act.isFinishing() || act.isDestroyed()) {
                    onFinished.run();
                    return;
                }
                showSummaryDialog(act, p, inst, succeeded, skipped, failed, wasCancelled, onFinished);
            });
        }, "StoreBatchUpdate");
        worker.setDaemon(true);
        worker.start();
    }

    /* ======================== STEP 4: SUMMARY & RETRY FAILED ======================== */

    private static void showSummaryDialog(Activity act, UiKit.Palette p, Instance inst,
                                          List<String> succeeded, List<String> skipped,
                                          List<FailedUpdate> failed, boolean cancelled,
                                          Runnable onFinished) {
        LinearLayout body = new LinearLayout(act);
        body.setOrientation(LinearLayout.VERTICAL);

        String header = I18n.t(cancelled ? S.store_batch_summary_cancelled
                : (failed.isEmpty() ? S.store_batch_summary_done : S.store_batch_summary_partial))
            + "\n" + I18n.t(S.store_batch_summary_ok, succeeded.size())
            + (skipped.isEmpty() ? "" : I18n.t(S.store_batch_summary_skipped, skipped.size()))
            + (failed.isEmpty() ? "" : I18n.t(S.store_batch_summary_failed, failed.size()));
        TextView htv = UiKit.text(act, header, 13.5f, p.textSecondary, UiKit.SANS);
        htv.setLineSpacing(dp(act, 2), 1f);
        body.addView(htv);

        if (!succeeded.isEmpty()) {
            addSummaryBlock(act, p, body, I18n.t(S.store_batch_block_updated, succeeded.size()),
                succeeded, p.greenPillText);
        }
        if (!failed.isEmpty()) {
            List<String> flines = new ArrayList<>(failed.size());
            for (FailedUpdate f : failed) flines.add(f.item.cand.pkg.displayTitle() + " — " + f.error);
            addSummaryBlock(act, p, body, I18n.t(S.store_batch_block_failed, failed.size()),
                flines, p.danger);
        }
        if (!skipped.isEmpty()) {
            addSummaryBlock(act, p, body, I18n.t(S.store_batch_block_skipped, skipped.size()),
                skipped, p.textSecondary);
        }

        ScrollView sv = UiKit.cappedScrollView(act, 0.55f);
        sv.addView(body);

        UiKit.StyledDialog sd = UiKit.styledDialog(act, p, I18n.t(S.store_batch_summary_title), sv);
        sd.dialog.setCancelable(false);

        ReliabilityMonitor.Incident firstSigkill = null;
        for (FailedUpdate f : failed) {
            if (f.sigkillIncident != null) { firstSigkill = f.sigkillIncident; break; }
        }
        if (firstSigkill != null) {
            final ReliabilityMonitor.Incident incRef = firstSigkill;
            sd.addAction(I18n.t(S.rel_btn_diagnose_fix), p.dangerSoft, p.danger, p.surfacePressed, () ->
                ReliabilityUi.showSigkillDialog(act, p, incRef));
        }
        if (!failed.isEmpty()) {
            sd.addAction(I18n.t(S.store_batch_retry_failed), p.surfaceMuted, p.accentText, p.surfacePressed, () -> {
                sd.dismiss();
                List<PreflightItem> retryQueue = new ArrayList<>(failed.size());
                for (FailedUpdate f : failed) retryQueue.add(f.item);
                executeBatchUpdates(act, p, inst, retryQueue, succeeded, skipped, true, onFinished);
            });
        }
        sd.addAction(I18n.t(S.store_batch_done_btn), p.accentSoft, p.accentText, p.accentPressed, () -> {
            sd.dismiss();
            onFinished.run();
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
