package today.honkai.oronix.input;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.provider.Settings;
import android.util.Log;
import today.honkai.oronix.WaylandServer;

/**
 * Shared OPPO / OnePlus Pencil side-button broadcast receiver used by both
 * WaylandPointerController (phone) and ExternalStylusController (external display).
 */
final class OplusPencilReceiver {
    private static final String ACTION_OPLUS_PENCIL_DOUBLE_CLICK = "com.oplus.ipemanager.action.PENCIL_DOUBLE_CLICK";
    private static final String ACTION_OPLUS_PENCIL_SINGLE_CLICK = "com.oplus.ipemanager.action.PENCIL_SINGLE_CLICK";

    interface Host {
        Context getContext();
        boolean canHandlePencilClick();
        void onEraserToggleRequested();
    }

    private final Host host;
    private boolean registered = false;

    private final BroadcastReceiver receiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            onPencilClickReceive(intent);
        }
    };

    OplusPencilReceiver(Host host) {
        this.host = host;
    }

    void register() {
        if (registered) return;
        Context ctx = host.getContext();
        if (ctx == null) return;
        IntentFilter f = new IntentFilter();
        f.addAction(ACTION_OPLUS_PENCIL_DOUBLE_CLICK);
        f.addAction(ACTION_OPLUS_PENCIL_SINGLE_CLICK);
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                ctx.registerReceiver(receiver, f, Context.RECEIVER_EXPORTED);
            } else {
                ctx.registerReceiver(receiver, f);
            }
            registered = true;
        } catch (Throwable t) {
            Log.w(WaylandServer.TAG, "OplusPencilReceiver.register failed: " + t);
        }
    }

    void unregister() {
        if (!registered) return;
        registered = false;
        Context ctx = host.getContext();
        if (ctx == null) return;
        try {
            ctx.unregisterReceiver(receiver);
        } catch (Throwable ignored) {}
    }

    private void onPencilClickReceive(Intent intent) {
        if (intent == null || !host.canHandlePencilClick()) return;
        Context ctx = host.getContext();
        if (ctx == null) return;
        String action = intent.getAction();
        int mode = -1;
        if (ACTION_OPLUS_PENCIL_DOUBLE_CLICK.equals(action)) {
            try {
                mode = Settings.Global.getInt(ctx.getContentResolver(), "ipe_pencil_double_click", 1);
            } catch (Throwable ignored) {
                mode = 1;
            }
        } else if (ACTION_OPLUS_PENCIL_SINGLE_CLICK.equals(action)) {
            mode = intent.getIntExtra("action", -1);
            if (mode < 0) {
                try {
                    mode = Settings.Global.getInt(ctx.getContentResolver(), "ipe_pencil_single_click", 0);
                } catch (Throwable ignored) {
                    mode = 0;
                }
            }
        }
        if (mode == 1) {
            host.onEraserToggleRequested();
        }
    }
}
