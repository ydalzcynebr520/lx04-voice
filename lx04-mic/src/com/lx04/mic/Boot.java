package com.lx04.mic;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

public class Boot extends BroadcastReceiver {
    @Override public void onReceive(Context context, Intent intent) {
        if (intent != null && (Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction())
                || Intent.ACTION_MY_PACKAGE_REPLACED.equals(intent.getAction()))) start(context, null);
    }

    static boolean start(Context context, String action) {
        try {
            if (context.startForegroundService(new Intent(context, MicService.class).setAction(action)) != null)
                return true;
            Log.w("lx04-mic", "MicService unavailable");
        } catch (RuntimeException e) {
            Log.w("lx04-mic", "start MicService", e);
        }
        return false;
    }
}
