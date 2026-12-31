package com.lx04.ai;

import android.os.Handler;
import android.os.Looper;

import java.util.concurrent.ExecutorService;
import java.util.function.BooleanSupplier;

/**
 * Root shell through the device's local adbd (127.0.0.1:5555, unauthenticated root shell).
 * No system partition modification and no helper daemon are required.
 */
public final class RootBridge {
    public interface Callback {
        void onDone(boolean ok, String output);
    }

    private static final ExecutorService POOL = new java.util.concurrent.ThreadPoolExecutor(
            1, 1, 0L, java.util.concurrent.TimeUnit.MILLISECONDS,
            new java.util.concurrent.ArrayBlockingQueue<>(8), r -> {
                Thread t = new Thread(r, "daai-root");
                t.setDaemon(true);
                return t;
            });
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final Object LOCK = new Object();
    private static AdbClient adb;

    private RootBridge() {}

    private static AdbClient ensureConnected() throws Exception {
        if (adb == null || !adb.isConnected()) {
            if (adb != null) {
                try { adb.close(); } catch (Throwable ignored) {}
                adb = null;
            }
            AdbClient c = new AdbClient("127.0.0.1", 5555);
            c.connect();
            adb = c;
        }
        return adb;
    }

    private static void dropConnection() {
        if (adb != null) {
            try { adb.close(); } catch (Throwable ignored) {}
            adb = null;
        }
    }

    /** Runs {@code cmd} on a serial background thread; callback is delivered on the main thread. */
    public static void exec(final String cmd, final Callback cb) {
        exec(cmd, 5000L, cb);
    }

    public static void exec(final String cmd, final long timeoutMs, final Callback cb) {
        execIf(cmd, timeoutMs, () -> true, cb);
    }

    /** Recheck after any queue, lock or connection wait, immediately before dispatch. */
    static void execIf(String cmd, long timeoutMs, BooleanSupplier current, Callback cb) {
        execIf(cmd, timeoutMs, current, null, cb);
    }

    static void execIf(String cmd, long timeoutMs, BooleanSupplier current, Runnable dispatched, Callback cb) {
        long deadline = android.os.SystemClock.elapsedRealtime() + timeoutMs;
        BooleanSupplier live = () -> android.os.SystemClock.elapsedRealtime() < deadline && current.getAsBoolean();
        try {
            POOL.execute(() -> {
                String[] r = execSync(cmd, timeoutMs, live, dispatched, deadline);
                if (cb != null) MAIN.post(() -> cb.onDone("0".equals(r[0]), r[1]));
            });
        } catch (java.util.concurrent.RejectedExecutionException full) {
            if (cb != null) MAIN.post(() -> cb.onDone(false, "队列繁忙"));
        }
    }

    /** Synchronous variant for worker threads. Returns {exitCode, output}. */
    public static String[] execSync(String cmd, long timeoutMs) {
        return execSync(cmd, timeoutMs, () -> true);
    }

    static String[] execSync(String cmd, long timeoutMs, BooleanSupplier current) {
        return execSync(cmd, timeoutMs, current, null);
    }

    static String[] execSync(String cmd, long timeoutMs, BooleanSupplier current, Runnable dispatch) {
        return execSync(cmd, timeoutMs, current, dispatch, Long.MAX_VALUE);
    }

    private static String[] execSync(String cmd, long timeoutMs, BooleanSupplier current, Runnable dispatch,
                                     long deadline) {
        synchronized (LOCK) {
            boolean dispatched = false;
            try {
                if (Thread.currentThread().isInterrupted() || !current.getAsBoolean())
                    return new String[]{"125", "操作已取消"};
                AdbClient c = ensureConnected();
                if (Thread.currentThread().isInterrupted() || !current.getAsBoolean())
                    return new String[]{"125", "操作已取消"};
                long budget = Math.min(timeoutMs, deadline - android.os.SystemClock.elapsedRealtime());
                if (budget <= 0) return new String[]{"125", "操作已过期"};
                if (dispatch != null) dispatch.run();
                dispatched = true;
                String raw = c.exec("(" + cmd + "); echo __rc=$?", budget);
                if (Thread.currentThread().isInterrupted()) return new String[]{"126", "派发结果未知"};
                if (raw.contains("[adb exec timeout")) {
                    dropConnection();
                    return new String[]{"124", "root shell 超时"};
                }
                String trimmed = raw.trim();
                String code = "126"; // Missing exit marker means a truncated or disconnected shell.
                int idx = trimmed.lastIndexOf("__rc=");
                if (idx >= 0) {
                    code = trimmed.substring(idx + 5).trim();
                    trimmed = trimmed.substring(0, idx).trim();
                } else {
                    code = "126";
                }
                return new String[]{code, trimmed};
            } catch (Throwable t) {
                dropConnection();
                if (dispatched) return new String[]{"126", "派发结果未知"};
                if (Thread.currentThread().isInterrupted()) return new String[]{"125", "操作已取消"};
                return new String[]{"1", "设备连接失败"};
            }
        }
    }

    // Android 8.1's am can print "Starting:" and then report an error with exit code 0.
    static boolean launched(String[] result) {
        return "0".equals(result[0]) && launched(true, result[1]);
    }

    static boolean modeStarted(boolean ok, String output) {
        return launched(ok, output) && (output.contains("Starting:") || output.contains("Status: ok"));
    }

    static boolean launched(boolean ok, String output) {
        if (!ok || output == null || output.trim().isEmpty()) return false;
        String text = output.toLowerCase(java.util.Locale.ROOT);
        return !text.contains("error:") && !text.contains("error type")
                && !text.contains("exception") && !text.contains("permission denial")
                && !text.contains("unable to resolve") && !text.contains("does not exist")
                && !text.contains("not found") && !text.contains("aborted")
                && !text.contains("timeout") && !text.contains("超时");
    }

    /** Recheck the foreground in the same shell as the tap, after waiting for LOCK.
     * Only called with fixed package, activity and coordinate constants. */
    static boolean tapIfFocused(String pkg, String activity, int x, int y) {
        String cmd = "F=$(dumpsys window windows 2>/dev/null | grep -m1 mCurrentFocus); "
                + "case \"$F\" in *" + pkg + "/*" + activity + "*) input tap " + x + " " + y
                + ";; *) exit 2;; esac";
        return "0".equals(execSync(cmd, 3500)[0]);
    }

    public static void warmUp() {
        exec("id -u", null);
    }
}
