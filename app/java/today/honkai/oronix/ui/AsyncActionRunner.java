package today.honkai.oronix.ui;

import android.app.Activity;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;
import java.lang.ref.WeakReference;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import today.honkai.oronix.I18n;
import today.honkai.oronix.S;
import today.honkai.oronix.core.HttpClient;
import today.honkai.oronix.distro.InstanceProvisioner;
import today.honkai.oronix.platform.ReliabilityUi;

/**
 * Shared bounded background executor + lifecycle-safe {@link UiKit.ProgressDialog} runner
 * with {@link HttpClient.CancelToken} support and unified {@link ReliabilityUi} error reporting.
 */
public final class AsyncActionRunner {
    public interface ProgressTask<T> {
        T run(HttpClient.CancelToken cancel, InstanceProvisioner.InstallListener progress) throws Exception;
    }

    public interface VoidProgressTask {
        void run(HttpClient.CancelToken cancel, InstanceProvisioner.InstallListener progress) throws Exception;
    }

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ExecutorService EXECUTOR = createExecutor();

    private AsyncActionRunner() {}

    private static ExecutorService createExecutor() {
        AtomicInteger seq = new AtomicInteger(1);
        ThreadFactory tf = r -> {
            Thread t = new Thread(r, "OronixWorker-" + seq.getAndIncrement());
            t.setDaemon(true);
            return t;
        };
        ThreadPoolExecutor pool = new ThreadPoolExecutor(
            4, 4, 30L, TimeUnit.SECONDS, new LinkedBlockingQueue<>(), tf);
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }

    public static void runBackground(Runnable task) {
        if (task == null) return;
        EXECUTOR.execute(task);
    }

    public static <T> void runAsync(Activity act, Callable<T> work,
                             Consumer<T> onSuccess, Consumer<Throwable> onError) {
        WeakReference<Activity> ref = new WeakReference<>(act);
        EXECUTOR.execute(() -> {
            try {
                T res = work.call();
                MAIN.post(() -> {
                    Activity a = ref.get();
                    if (a == null || a.isFinishing() || a.isDestroyed()) return;
                    if (onSuccess != null) onSuccess.accept(res);
                });
            } catch (Throwable e) {
                MAIN.post(() -> {
                    Activity a = ref.get();
                    if (a == null || a.isFinishing() || a.isDestroyed()) return;
                    if (onError != null) onError.accept(e);
                });
            }
        });
    }

    static HttpClient.CancelToken runWithProgress(Activity act, UiKit.Palette p, String title,
                                              boolean cancellable, VoidProgressTask task, Runnable onSuccess) {
        return runWithProgress(act, p, title, null, cancellable, null, task, onSuccess, null, null);
    }

    public static HttpClient.CancelToken runWithProgress(Activity act, UiKit.Palette p, String title,
                                              String initialMessage, boolean cancellable, String errorTitle,
                                              VoidProgressTask task, Runnable onSuccess,
                                              Runnable onCancelled, Consumer<Throwable> onError) {
        return runWithProgress(act, p, title, initialMessage, cancellable, errorTitle,
            (cancel, progress) -> {
                task.run(cancel, progress);
                return null;
            },
            ignored -> { if (onSuccess != null) onSuccess.run(); },
            onCancelled, onError);
    }

    public static <T> HttpClient.CancelToken runWithProgress(Activity act, UiKit.Palette p, String title,
                                                  String initialMessage, boolean cancellable, String errorTitle,
                                                  ProgressTask<T> task, Consumer<T> onSuccess,
                                                  Runnable onCancelled, Consumer<Throwable> onError) {
        HttpClient.CancelToken cancel = new HttpClient.CancelToken();
        if (act == null || act.isFinishing() || act.isDestroyed()) return cancel;

        String initMsg = initialMessage != null ? initialMessage : I18n.t(S.common_preparing);
        UiKit.ProgressDialog pd = UiKit.styledProgressDialog(act, p, title, initMsg, cancellable ? cancel::cancel : null);
        if (act instanceof OronixActivity) {
            OronixActivity oa = (OronixActivity) act;
            oa.trackProgress(pd);
            if (cancellable) oa.trackCancel(cancel);
        }
        WeakReference<Activity> ref = new WeakReference<>(act);

        EXECUTOR.execute(() -> {
            try {
                T result = task.run(cancel, (text, pct) -> MAIN.post(() -> {
                    Activity a = ref.get();
                    if (a != null && !a.isFinishing() && !a.isDestroyed() && pd.isShowing()) {
                        pd.update(text, pct);
                    }
                }));
                MAIN.post(() -> {
                    Activity a = ref.get();
                    clearTracking(a, pd, cancel);
                    pd.dismiss();
                    if (a == null || a.isFinishing() || a.isDestroyed()) return;
                    if (onSuccess != null) onSuccess.accept(result);
                });
            } catch (HttpClient.CancelledException e) {
                MAIN.post(() -> {
                    Activity a = ref.get();
                    clearTracking(a, pd, cancel);
                    pd.dismiss();
                    if (a == null || a.isFinishing() || a.isDestroyed()) return;
                    if (onCancelled != null) {
                        onCancelled.run();
                    } else {
                        Toast.makeText(a, I18n.t(S.tapply_cancelled_reason), Toast.LENGTH_SHORT).show();
                    }
                });
            } catch (Throwable e) {
                MAIN.post(() -> {
                    Activity a = ref.get();
                    clearTracking(a, pd, cancel);
                    pd.dismiss();
                    if (a == null || a.isFinishing() || a.isDestroyed()) return;
                    if (onError != null) {
                        onError.accept(e);
                    } else {
                        showError(a, p, errorTitle, e);
                    }
                });
            }
        });
        return cancel;
    }

    public static void showError(Activity act, UiKit.Palette p, String errorTitle, Throwable error) {
        if (act == null || act.isFinishing() || act.isDestroyed()) return;
        String t = (errorTitle != null && !errorTitle.isEmpty()) ? errorTitle : I18n.t(S.setsec_op_failed);
        ReliabilityUi.showOperationErrorDialog(act, p, t, error, null);
    }

    private static void clearTracking(Activity a, UiKit.ProgressDialog pd, HttpClient.CancelToken cancel) {
        if (a instanceof OronixActivity) {
            OronixActivity oa = (OronixActivity) a;
            oa.clearProgress(pd);
            oa.clearCancel(cancel);
        }
    }
}
