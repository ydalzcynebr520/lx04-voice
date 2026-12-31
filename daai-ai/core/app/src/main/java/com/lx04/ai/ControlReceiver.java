package com.lx04.ai;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** The manifest permission checks the sender before delivery, including explicit broadcasts. */
public class ControlReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context context, Intent intent) {
        if (context == null || intent == null) return;
        String action = intent.getAction();
        if (!BridgeService.ACTION_START.equals(action) && !BridgeService.ACTION_STOP.equals(action)
                && !BridgeService.ACTION_RELOAD.equals(action) && !BridgeService.ACTION_SIMULATE.equals(action)) {
            return;
        }
        if (!BridgeService.ACTION_STOP.equals(action) && !Cfg.load(context).enabled) return;
        Intent svc = new Intent(context, BridgeService.class).setAction(action);
        if (BridgeService.ACTION_SIMULATE.equals(action)) {
            if (PcMic.blocked()) {
                if (isOrderedBroadcast()) setResultCode(-1);
                return;
            }
            String text = intent.getStringExtra("text");
            if (text == null || text.trim().isEmpty()) return;
            svc.putExtra("text", text.trim());
        }
        if (!BridgeService.start(context, svc) && isOrderedBroadcast()) setResultCode(-1);
    }
}
