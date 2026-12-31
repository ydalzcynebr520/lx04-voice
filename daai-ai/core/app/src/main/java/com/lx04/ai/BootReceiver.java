package com.lx04.ai;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Private receiver. Existing alarms must survive boot/update even with interception off. */
public final class BootReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context context, Intent intent) {
        if (intent == null) return;
        String action = intent.getAction();
        if (!Intent.ACTION_BOOT_COMPLETED.equals(action)
                && !Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)) return;
        DiagLog.init(context);
        Context app = context.getApplicationContext();
        PendingResult pending = goAsync();
        new Thread(() -> {
            try {
                Cfg cfg = Cfg.load(app);
                boolean restore = Cfg.flag(app, "restorePending") || (!cfg.enabled && (Cfg.flag(app, "labOwned")
                        || Cfg.flag(app, "legacyLabProbe") || Cfg.flag(app, "schedulePending") || DuraSpeed.owned(app)));
                if (cfg.enabled || restore) {
                    Intent service = new Intent(app, BridgeService.class).putExtra("revision", cfg.revision)
                            .setAction(restore ? BridgeService.ACTION_STOP : BridgeService.ACTION_START);
                    BridgeService.start(app, service);
                }
            } catch (RuntimeException failure) {
                BridgeService.sLastError = "开机加载配置失败";
            } finally {
                try { Reminders.rescheduleAll(app); }
                finally { pending.finish(); }
            }
        }, "daai-rearm").start();
    }
}
