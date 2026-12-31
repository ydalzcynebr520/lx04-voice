package com.lx04.mic;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Receives adb-driven MIC_ON / MIC_OFF broadcasts (sender must hold INJECT_EVENTS). */
public class ControlReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context context, Intent intent) {
        if (intent == null) return;
        String action = intent.getAction();
        if (!MicService.ACTION_MIC_ON.equals(action) && !MicService.ACTION_MIC_OFF.equals(action)) return;
        if (!Boot.start(context, action) && isOrderedBroadcast()) setResultCode(-1);
    }
}
