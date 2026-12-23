package today.honkai.oronix.store;

import android.app.Activity;
import android.content.Context;
import android.text.format.Formatter;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import today.honkai.oronix.I18n;
import today.honkai.oronix.LinuxService;
import today.honkai.oronix.S;
import today.honkai.oronix.core.HttpClient;
import today.honkai.oronix.distro.InstanceStore;
import today.honkai.oronix.distro.SharedNixStore;
import today.honkai.oronix.platform.ReliabilityLogic;
import today.honkai.oronix.platform.ReliabilityMonitor;
import today.honkai.oronix.platform.ReliabilityUi;
import today.honkai.oronix.ui.UiKit;

/**
 * Shared UI flows for shared /nix/store garbage collection, empty-store cache wiping,
 * post-instance-delete reclaim prompts, and StoreActivity inline uninstall reclaim bars.
 */
public final class NixGcHelper {
    private NixGcHelper() {}

    public static void confirmAndRunGc(Activity act, UiKit.Palette p, Runnable onDone) {
        if (act == null || act.isFinishing() || act.isDestroyed()) return;
        if (SharedNixStore.isNixBusy()) {
            Toast.makeText(act, I18n.t(S.rel_gc_busy_toast), Toast.LENGTH_SHORT).show();
            return;
        }
        int remaining = InstanceStore.list(act).size();
        if (remaining <= 0) {
            if (SharedNixStore.hasSharedNixStoreEntries(act)) {
                confirmAndRunWipeEmptyStore(act, p, onDone);
            } else {
                Toast.makeText(act, I18n.t(S.rel_gc_empty_toast), Toast.LENGTH_SHORT).show();
            }
            return;
        }
        String msg = I18n.t(S.setsec_stor_gc_confirm_msg);
        int running = LinuxService.runningCount();
        if (running > 0) msg += I18n.t(S.rel_gc_running_note, running);
        UiKit.styledConfirmDialog(act, p, I18n.t(S.setsec_stor_gc_confirm_title),
            msg, I18n.t(S.setsec_stor_gc_btn), true, () -> runGcNow(act, p, onDone));
    }

    static void confirmAndRunWipeEmptyStore(Activity act, UiKit.Palette p, Runnable onDone) {
        if (act == null || act.isFinishing() || act.isDestroyed()) return;
        if (SharedNixStore.isNixBusy()) {
            Toast.makeText(act, I18n.t(S.rel_gc_busy_toast), Toast.LENGTH_SHORT).show();
            return;
        }
        UiKit.styledConfirmDialog(act, p, I18n.t(S.rel_wipe_store_title),
            I18n.t(S.rel_wipe_store_msg), I18n.t(S.rel_wipe_store_btn), true,
            () -> runWipeEmptyStoreNow(act, p, onDone));
    }

    public static void maybePromptPendingGc(Activity act, UiKit.Palette p, Runnable onDone) {
        if (act == null || act.isFinishing() || act.isDestroyed()) return;
        String deletedName = ReliabilityMonitor.consumePendingPostDeleteGc();
        if (deletedName == null) return;

        int remaining = InstanceStore.list(act).size();
        boolean hasEntries = SharedNixStore.hasSharedNixStoreEntries(act);
        boolean busy = SharedNixStore.isNixBusy();
        ReliabilityLogic.GcMode mode = ReliabilityLogic.chooseGcReclaimMode(remaining, hasEntries, busy);
        if (mode == ReliabilityLogic.GcMode.NONE) return;

        if (mode == ReliabilityLogic.GcMode.NIX_GC) {
            String msg = I18n.t(S.rel_gc_post_delete_msg, deletedName);
            int running = LinuxService.runningCount();
            if (running > 0) msg += I18n.t(S.rel_gc_running_note, running);

            TextView tv = UiKit.text(act, msg, 14f, p.textSecondary, UiKit.SANS);
            tv.setLineSpacing(UiKit.dp(act, 3), 1f);
            tv.setPadding(UiKit.dp(act, 2), 0, UiKit.dp(act, 2), 0);
            UiKit.StyledDialog sd = UiKit.styledDialog(act, p, I18n.t(S.rel_gc_post_delete_title), tv);
            sd.addAction(I18n.t(S.rel_gc_later), p.surfaceMuted, p.textSecondary, p.surfacePressed, sd::dismiss);
            sd.addAction(I18n.t(S.rel_gc_reclaim_now), p.accentSoft, p.accentText, p.accentPressed, () -> {
                sd.dismiss();
                runGcNow(act, p, onDone);
            });
            sd.show();
        } else if (mode == ReliabilityLogic.GcMode.WIPE_EMPTY_STORE) {
            TextView tv = UiKit.text(act, I18n.t(S.rel_wipe_store_msg), 14f, p.textSecondary, UiKit.SANS);
            tv.setLineSpacing(UiKit.dp(act, 3), 1f);
            tv.setPadding(UiKit.dp(act, 2), 0, UiKit.dp(act, 2), 0);
            UiKit.StyledDialog sd = UiKit.styledDialog(act, p, I18n.t(S.rel_wipe_store_title), tv);
            sd.addAction(I18n.t(S.rel_gc_later), p.surfaceMuted, p.textSecondary, p.surfacePressed, sd::dismiss);
            sd.addAction(I18n.t(S.rel_wipe_store_btn), p.dangerSoft, p.danger, p.surfacePressed, () -> {
                sd.dismiss();
                runWipeEmptyStoreNow(act, p, onDone);
            });
            sd.show();
        }
    }

    static void runGcNow(Activity act, UiKit.Palette p, Runnable onDone) {
        if (act == null || act.isFinishing() || act.isDestroyed()) return;
        Context app = act.getApplicationContext();
        HttpClient.CancelToken cancel = new HttpClient.CancelToken();
        UiKit.ProgressDialog pd = UiKit.styledProgressDialog(
            act, p, I18n.t(S.setsec_stor_gc_prog_title), I18n.t(S.common_preparing), cancel::cancel);

        Thread t = new Thread(() -> {
            try {
                SharedNixStore.GcResult res = SharedNixStore.collectGarbageWithResult(app, cancel, (text, pct) ->
                    act.runOnUiThread(() -> {
                        if (!act.isFinishing() && !act.isDestroyed() && pd.isShowing()) {
                            pd.update(text, pct);
                        }
                    }));
                NixStoreRepo.pruneOrphanedIndexes(app);
                act.runOnUiThread(() -> {
                    pd.dismiss();
                    if (act.isFinishing() || act.isDestroyed()) return;
                    Toast.makeText(act, formatGcToast(act, res), Toast.LENGTH_LONG).show();
                    if (onDone != null) onDone.run();
                });
            } catch (HttpClient.CancelledException e) {
                act.runOnUiThread(() -> {
                    pd.dismiss();
                    if (!act.isFinishing() && !act.isDestroyed()) {
                        Toast.makeText(act, I18n.t(S.tapply_cancelled_reason), Toast.LENGTH_SHORT).show();
                    }
                });
            } catch (Throwable e) {
                act.runOnUiThread(() -> {
                    pd.dismiss();
                    if (!act.isFinishing() && !act.isDestroyed()) {
                        ReliabilityUi.showOperationErrorDialog(act, p, I18n.t(S.setsec_op_failed), e, null);
                    }
                });
            }
        }, "OronixNixGc");
        t.setDaemon(true);
        t.start();
    }

    private static void runWipeEmptyStoreNow(Activity act, UiKit.Palette p, Runnable onDone) {
        if (act == null || act.isFinishing() || act.isDestroyed()) return;
        Context app = act.getApplicationContext();
        UiKit.ProgressDialog pd = UiKit.styledProgressDialog(
            act, p, I18n.t(S.rel_wipe_store_title), I18n.t(S.rel_wipe_store_prog), null);

        Thread t = new Thread(() -> {
            try {
                boolean wiped = SharedNixStore.wipeSharedNixStore(app);
                if (wiped) NixStoreRepo.deleteAllTsvCaches(app);
                act.runOnUiThread(() -> {
                    pd.dismiss();
                    if (act.isFinishing() || act.isDestroyed()) return;
                    Toast.makeText(act, I18n.t(wiped ? S.rel_wipe_store_done : S.rel_gc_busy_toast),
                        Toast.LENGTH_SHORT).show();
                    if (onDone != null) onDone.run();
                });
            } catch (Throwable e) {
                act.runOnUiThread(() -> {
                    pd.dismiss();
                    if (!act.isFinishing() && !act.isDestroyed()) {
                        ReliabilityUi.showOperationErrorDialog(act, p, I18n.t(S.setsec_op_failed), e, null);
                    }
                });
            }
        }, "OronixWipeStore");
        t.setDaemon(true);
        t.start();
    }

    private static String formatGcToast(Context ctx, SharedNixStore.GcResult res) {
        if (res != null && res.freedBytes > 0L) {
            String sz = Formatter.formatShortFileSize(ctx, res.freedBytes);
            return I18n.p(S.rel_gc_freed_one, S.rel_gc_freed_other, res.deletedPaths, res.deletedPaths, sz);
        }
        if (res != null && res.freedBytes == 0L && res.deletedPaths == 0) {
            return I18n.t(S.rel_gc_nothing_to_free);
        }
        return I18n.t(S.distro_stage_gc_done);
    }

    /** Creates an initially hidden inline reclaim bar container for StoreActivity. */
    static LinearLayout createUninstallReclaimBar(Activity act, UiKit.Palette p) {
        LinearLayout bar = new LinearLayout(act);
        bar.setOrientation(LinearLayout.VERTICAL);
        bar.setBackground(UiKit.roundRectStroke(act, p.surface, p.stroke, 0.8f, 14f));
        bar.setPadding(UiKit.dp(act, 14), UiKit.dp(act, 10), UiKit.dp(act, 12), UiKit.dp(act, 10));
        bar.setVisibility(View.GONE);
        return bar;
    }

    static void updateUninstallReclaimBar(Activity act, UiKit.Palette p, LinearLayout bar,
                                          int uninstalledCount, boolean dismissed,
                                          Runnable onDismiss, Runnable onGcDone) {
        if (bar == null || act == null || act.isFinishing() || act.isDestroyed()) return;
        if (uninstalledCount <= 0 || dismissed || SharedNixStore.isNixBusy() || !SharedNixStore.hasSharedNixStoreEntries(act)) {
            bar.setVisibility(View.GONE);
            return;
        }
        bar.removeAllViews();
        TextView msg = UiKit.text(act,
            I18n.p(S.rel_store_reclaim_one, S.rel_store_reclaim_other, uninstalledCount, uninstalledCount),
            12.5f, p.textPrimary, UiKit.SANS_MED);
        bar.addView(msg, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout btns = new LinearLayout(act);
        btns.setOrientation(LinearLayout.HORIZONTAL);
        btns.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout gcBtn = UiKit.tonalButton(act, I18n.t(S.rel_gc_reclaim_now), 0,
            p.accentSoft, p.accentText, p.accentPressed);
        gcBtn.setMinimumHeight(UiKit.dp(act, 32));
        gcBtn.setPadding(UiKit.dp(act, 12), UiKit.dp(act, 5), UiKit.dp(act, 12), UiKit.dp(act, 5));
        gcBtn.setOnClickListener(v -> confirmAndRunGc(act, p, onGcDone));
        btns.addView(gcBtn);

        LinearLayout laterBtn = UiKit.tonalButton(act, I18n.t(S.rel_gc_later), 0,
            p.surfaceMuted, p.textSecondary, p.surfacePressed);
        laterBtn.setMinimumHeight(UiKit.dp(act, 32));
        laterBtn.setPadding(UiKit.dp(act, 12), UiKit.dp(act, 5), UiKit.dp(act, 12), UiKit.dp(act, 5));
        laterBtn.setOnClickListener(v -> {
            bar.setVisibility(View.GONE);
            if (onDismiss != null) onDismiss.run();
        });
        btns.addView(laterBtn, UiKit.lpWrap(act, 8, 0, 0, 0));

        bar.addView(btns, UiKit.lpMatchWrap(act, 8, 0));
        bar.setVisibility(View.VISIBLE);
    }
}
