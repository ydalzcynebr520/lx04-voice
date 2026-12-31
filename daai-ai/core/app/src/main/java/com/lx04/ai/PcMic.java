package com.lx04.ai;

import android.content.ContentProviderClient;
import android.content.Context;
import android.content.pm.ProviderInfo;
import android.database.ContentObserver;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/** Notification is only a hint. Always read the bit back from the expected provider off-main. */
final class PcMic {
    static final MicGate gate = new MicGate();
    private static final Uri URI = Uri.parse("content://com.lx04.mic.status/held");
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ExecutorService READER = Executors.newSingleThreadExecutor(
            r -> new Thread(r, "daai-mic-status"));
    private static final AtomicBoolean queued = new AtomicBoolean();
    private static volatile Context app;
    private static boolean observing;
    private static volatile boolean legacy;

    private static final ContentObserver OBSERVER = new ContentObserver(MAIN) {
        @Override public void onChange(boolean selfChange) { refresh(); }
    };

    private PcMic() {}

    static void init(Context context) {
        app = context.getApplicationContext();
        refresh();
    }

    static boolean blocked() { return gate.blocked(); }

    static long pollMs() {
        if (!gate.known()) return 750L;
        return legacy ? 2200L : 5000L;
    }

    static void refresh() {
        if (!queued.compareAndSet(false, true)) return;
        READER.execute(() -> {
            try {
                TimedWork.run(3000L, PcMic::readNow);
            } catch (Exception unavailable) {
                publish(null);
            } finally {
                queued.set(false);
            }
        });
    }

    // Compatibility with legacy packages built before versionCode 10000. Do not read recordings or modify init.
    private static Boolean readLegacy() {
        try {
            legacy = app.getPackageManager().getPackageInfo("com.lx04.mic", 0).versionCode < 10000;
        } catch (android.content.pm.PackageManager.NameNotFoundException absent) {
            legacy = false;
            return false;
        }
        if (!legacy) return null;
        String[] result = RootBridge.execSync("V=$(getprop init.svc.mivpm); echo VPM=$V; "
                + "if [ \"$V\" = stopped ] && pidof com.lx04.mic >/dev/null; then echo MIC=1; "
                + "if ps -A -o ARGS 2>/dev/null | grep -E '^([^ ]*/)?tinycap .* -d 1 ' >/dev/null; "
                + "then echo ADC=1; else dumpsys window windows 2>/dev/null | grep -m1 LX04MicOrb; fi; fi; true", 2000L);
        if (!"0".equals(result[0]) || !result[1].matches("(?s).*VPM=(running|stopped).*")) return null;
        return MicGate.legacyHeld(result[1]);
    }

    /** Also used by the alarm worker when the foreground service is disabled. */
    static synchronized boolean readNow() {
        if (Thread.currentThread().isInterrupted()) return true;
        Boolean held = null;
        try {
            ProviderInfo info = app.getPackageManager().resolveContentProvider(URI.getAuthority(), 0);
            if (info == null || !"com.lx04.mic".equals(info.packageName)) {
                held = readLegacy();
            } else {
                legacy = false;
                if (!observing) {
                    try {
                        app.getContentResolver().registerContentObserver(URI, false, OBSERVER);
                        observing = true;
                    } catch (RuntimeException e) { DiagLog.w("DaAiAI", "mic observer unavailable", e); }
                }
                try (ContentProviderClient client = app.getContentResolver().acquireUnstableContentProviderClient(URI)) {
                    Bundle state = client == null ? null : client.call("getMicState", null, null);
                    if (state != null && state.get("held") instanceof Boolean) held = state.getBoolean("held");
                }
            }
        } catch (Exception e) {
            DiagLog.w("DaAiAI", "mic state unavailable", e);
        }
        if (Thread.currentThread().isInterrupted()) return true;
        publish(held);
        return blocked();
    }

    private static void publish(Boolean held) {
        if (gate.observe(held)) {
            final int observed = gate.epoch();
            MAIN.post(() -> {
                if (gate.epoch() == observed) BridgeService.onMicChanged(gate.blocked());
            });
        }
    }
}
