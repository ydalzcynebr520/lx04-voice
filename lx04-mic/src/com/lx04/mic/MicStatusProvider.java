package com.lx04.mic;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.Process;
import android.util.Log;

/** Read-only occupancy bit for the independently signed DaAi service. No control or config IPC. */
public final class MicStatusProvider extends ContentProvider {
    private static final Uri URI = Uri.parse("content://com.lx04.mic.status/held");
    static final MicState STATE = new MicState();

    static void changed(Context context) {
        try {
            context.getContentResolver().notifyChange(URI, null, false);
        } catch (RuntimeException e) {
            Log.w("lx04-mic", "status notification unavailable", e);
        }
    }

    @Override public boolean onCreate() { return true; }

    @Override public Bundle call(String method, String arg, Bundle extras) {
        if (!"getMicState".equals(method)) return null;
        int uid = Binder.getCallingUid();
        if (uid != Process.myUid() && uid != 0 && uid != 2000) {
            String[] packages = getContext().getPackageManager().getPackagesForUid(uid);
            if (packages == null || !java.util.Arrays.asList(packages).contains("com.lx04.ai"))
                throw new SecurityException("Not an LX04 client");
        }
        Bundle result = new Bundle();
        result.putBoolean("held", STATE.held);
        return result;
    }

    @Override public Cursor query(Uri uri, String[] columns, String where, String[] args, String order) { return null; }
    @Override public String getType(Uri uri) { return null; }
    @Override public Uri insert(Uri uri, ContentValues values) { return null; }
    @Override public int update(Uri uri, ContentValues values, String where, String[] args) { return 0; }
    @Override public int delete(Uri uri, String where, String[] args) { return 0; }
}
