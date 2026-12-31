package com.lx04.mic;

import java.util.Locale;

/** Display coordinates in usable pixels, excluding system decor. */
final class OrbBounds {
    final int width, height, left, right, top, bottom;

    OrbBounds(int w, int h) {
        float scale = Math.min(1f, Math.min(w / 480f, h / 320f));
        width = Math.round(304 * scale);
        height = Math.round(76 * scale);
        left = Math.round(14 * scale);
        right = Math.max(left, w - width - left);
        top = Math.round(12 * scale);
        bottom = Math.max(top, h - height - Math.round(64 * scale));
    }

    int x(int value) { return Math.max(left, Math.min(right, value)); }
    int y(int value) { return Math.max(top, Math.min(bottom, value)); }

    static boolean hide(String focus) {
        String f = focus.toLowerCase(Locale.ROOT);
        return f.contains("com.lx04.ai.settings") || f.contains("com.android.settings")
                || f.contains("com.android.systemui") || f.contains("permissioncontroller")
                || f.contains("packageinstaller") || f.contains("statusbar")
                || f.contains("notificationshade") || f.contains("settingsactivity");
    }

    static boolean lockScreen(String focus) {
        return focus.contains("LockScreenActivity") || focus.contains(".module.lockscreen.");
    }
}
