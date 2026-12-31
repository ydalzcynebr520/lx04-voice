package com.lx04.ai;

import android.content.Context;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** Logcat + small persistent ring file (app files/diag.log) for voice-takeover diagnostics. */
public final class DiagLog {
    private static final Object LOCK = new Object();
    private static volatile File FILE;
    private static final long MAX_BYTES = 256 * 1024;

    private DiagLog() {}

    public static void init(Context c) {
        try {
            FILE = new File(c.getApplicationContext().getFilesDir(), "diag.log");
        } catch (Throwable ignored) {}
    }

    public static void i(String tag, String msg) {
        Log.i(tag, msg == null ? "null" : msg);
        append(tag, msg);
    }

    public static void w(String tag, String msg) {
        w(tag, msg, null);
    }

    public static void w(String tag, String msg, Throwable t) {
        Log.w(tag, msg == null ? "null" : msg, t);
        String extra = "";
        if (t != null) extra = " (" + t.getClass().getSimpleName() + ": " + t.getMessage() + ")";
        append(tag, (msg == null ? "null" : msg) + extra);
    }

    private static void append(String tag, String msg) {
        File f = FILE;
        if (f == null) return;
        synchronized (LOCK) {
            try {
                if (f.length() > MAX_BYTES) f.delete();
                String ts = new SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US).format(new Date());
                String line = ts + " " + tag + ": " + (msg == null ? "null" : msg) + "\n";
                FileOutputStream out = new FileOutputStream(f, true);
                try {
                    out.write(line.getBytes(StandardCharsets.UTF_8));
                } finally {
                    out.close();
                }
            } catch (Throwable ignored) {}
        }
    }
}
