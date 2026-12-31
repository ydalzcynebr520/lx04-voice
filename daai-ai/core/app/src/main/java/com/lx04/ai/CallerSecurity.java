package com.lx04.ai;

import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Binder;
import android.os.Process;

/**
 * For synchronous Binder calls into CfgProvider only. On Android 8.1 a manifest
 * receiver runs after Binder delivery and getCallingUid() can be our own uid.
 *
 * The settings app is a separate package by design, so package-name checks alone
 * are insufficient.  We also require it to be signed with the same certificate
 * as the core package.  The shell and root UIDs remain allowed for the documented
 * adb diagnostics and installation flow.
 */
public final class CallerSecurity {
    private static final String SETTINGS_PACKAGE = "com.lx04.ai.settings";

    private CallerSecurity() {}

    public static boolean isTrustedCaller(Context context) {
        if (context == null) return false;
        int uid = Binder.getCallingUid();
        if (uid == Process.myUid() || uid == Process.ROOT_UID || uid == Process.SHELL_UID
                || uid == Process.SYSTEM_UID) {
            return true;
        }
        try {
            PackageManager pm = context.getPackageManager();
            String[] packages = pm.getPackagesForUid(uid);
            if (packages == null) return false;
            for (String pkg : packages) {
                if (SETTINGS_PACKAGE.equals(pkg)
                        && pm.checkSignatures(context.getPackageName(), pkg)
                        == PackageManager.SIGNATURE_MATCH) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
            // A failed identity lookup must fail closed.
        }
        return false;
    }
}
