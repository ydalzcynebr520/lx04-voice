package com.lx04.ai;

import android.content.Context;
import java.util.function.BooleanSupplier;

/** Only manage this application's row on the target ROM. Never change global power settings. */
final class DuraSpeed {
    private static final String OWNED = "powerRowOwned";
    private static final String CHECK = "DB=/data/data/com.mediatek.duraspeed/databases/runningbooster_app.db; "
            + "[ -f \"$DB\" ] && [ -s \"$DB\" ] && command -v sqlite3 >/dev/null || exit 2; ";
    private static final String ROW = " where packages_name='com.lx04.ai'";
    private static final String READ = "select whitelist_status from whitelist_settings" + ROW + ";";

    static boolean owned(Context c) { return Cfg.flag(c, OWNED); }

    static void sync(Context app, boolean enable, BooleanSupplier current, Runnable finished) {
        if (!enable && !owned(app)) { finished.run(); return; }
        if (!"lx04".equalsIgnoreCase(android.os.Build.DEVICE) && !"lx04".equalsIgnoreCase(android.os.Build.MODEL)) {
            finished.run();
            return;
        }
        RootBridge.execIf(CHECK + "sqlite3 -readonly \"$DB\" \"" + READ + "\"", 6000L, current, (ok, out) -> {
            if (!current.getAsBoolean()) { finished.run(); return; }
            String target = enable ? "1" : "0";
            if (!ok || !out.matches("[01]")) {
                BridgeService.sLastError = "未确认本应用的省电白名单，未修改系统设置";
                finished.run();
                return;
            }
            if (target.equals(out)) {
                if (!enable) Cfg.mark(app, OWNED, false);
                finished.run();
                return;
            }
            if (enable && !Cfg.mark(app, OWNED, true)) {
                BridgeService.sLastError = "无法保存省电设置原值";
                finished.run();
                return;
            }
            // The only owned transition is a confirmed single row from zero to one.
            String sql = "begin immediate; update whitelist_settings set whitelist_status=" + target + ROW
                    + " and whitelist_status=" + out
                    + " and (select count(*) from whitelist_settings" + ROW + ")=1; "
                    + "select changes(); " + READ + " commit;";
            RootBridge.execIf(CHECK + "sqlite3 -bail \"$DB\" \"" + sql + "\"", 6000L,
                    () -> current.getAsBoolean() && owned(app), (written, result) -> {
                if (current.getAsBoolean()) {
                    if (!written || !result.replace("\r", "").equals("1\n" + target))
                        BridgeService.sLastError = "本应用省电白名单写入未确认";
                    else if (!enable && !Cfg.mark(app, OWNED, false))
                        BridgeService.sLastError = "省电恢复标记未清除";
                    else DiagLog.i("DaAiAI", "power row verified enabled=" + enable);
                }
                finished.run();
            });
        });
    }

    private DuraSpeed() {}
}
