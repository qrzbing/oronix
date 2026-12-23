package today.honkai.oronix.portal;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;

/** Translucent host Activity forwarding xdg-desktop-portal FileChooser calls to Android SAF. */
public final class PortalActivity extends Activity {
    static final String EXTRA_REQ_ID = "req_id";
    static final String EXTRA_SAF_INTENT = "saf_intent";
    private static final int REQ_SAF = 701;
    private static final String STATE_LAUNCHED = "launched";

    private int reqId;
    private boolean launched;
    private boolean delivered;

    @SuppressWarnings("deprecation")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        reqId = getIntent() != null ? getIntent().getIntExtra(EXTRA_REQ_ID, 0) : 0;
        if (reqId == 0 || !PortalBridge.attachPickerActivity(reqId, this)) {
            delivered = true;
            finish();
            return;
        }
        launched = savedInstanceState != null && savedInstanceState.getBoolean(STATE_LAUNCHED, false);
        if (!launched) {
            Intent saf = getIntent().getParcelableExtra(EXTRA_SAF_INTENT);
            if (saf == null) {
                delivered = true;
                PortalBridge.onPickerResult(reqId, RESULT_CANCELED, null, this);
                return;
            }
            launched = true;
            try {
                startActivityForResult(saf, REQ_SAF);
            } catch (Throwable t) {
                delivered = true;
                PortalBridge.onPickerResult(reqId, RESULT_CANCELED, null, this);
            }
        }
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putBoolean(STATE_LAUNCHED, launched);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_SAF && !delivered) {
            delivered = true;
            PortalBridge.onPickerResult(reqId, resultCode, data, this);
        }
    }

    @SuppressWarnings("deprecation")
    void finishSafely() {
        if (!isFinishing() && !isDestroyed()) {
            finishActivity(REQ_SAF);
            finish();
            overridePendingTransition(0, 0);
        }
    }

    @Override
    protected void onDestroy() {
        if (isFinishing()) {
            if (!delivered && reqId != 0) {
                delivered = true;
                PortalBridge.onPickerResult(reqId, RESULT_CANCELED, null, null);
            } else if (reqId != 0) {
                PortalBridge.onPickerActivityFinished(reqId);
            }
        }
        super.onDestroy();
    }
}
