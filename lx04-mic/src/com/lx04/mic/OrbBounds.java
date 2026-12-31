package com.lx04.mic;

import java.util.Locale;

/** Display coordinates in usable pixels, excluding the bottom navigation area. */
final class OrbBounds {
    private static final float WIDTH = 420f, HEIGHT = 112f;
    private static final float COMPACT_WIDTH = 360f, COMPACT_HEIGHT = 96f;
    private final int displayWidth, displayHeight;
    private final boolean compact;
    final int width, height, left, right, top, bottom;

    OrbBounds(int w, int h) { this(w, h, false); }

    OrbBounds(int w, int h, boolean compact) {
        displayWidth = w;
        displayHeight = h;
        this.compact = compact;
        float designWidth = compact ? COMPACT_WIDTH : WIDTH;
        float designHeight = compact ? COMPACT_HEIGHT : HEIGHT;
        float margin = 14f;
        float availableWidth = Math.max(1f, w - margin * 2f);
        float availableHeight = Math.max(1f, h - margin * 2f - 56f);
        float scale = Math.min(1f, Math.min(availableWidth / designWidth, availableHeight / designHeight));
        width = Math.max(1, Math.round(designWidth * scale));
        height = Math.max(1, Math.round(designHeight * scale));
        left = Math.min(Math.max(0, (w - width) / 2), Math.max(6, Math.round(margin * scale)));
        right = Math.max(left, w - width - left);
        top = Math.min(Math.max(0, h - height), Math.max(6, Math.round(12f * scale)));
        bottom = Math.max(top, h - height - Math.round(56f * scale));
    }

    boolean matches(int w, int h, boolean locked) {
        return w == displayWidth && h == displayHeight && locked == compact;
    }

    int x(int value) { return Math.max(left, Math.min(right, value)); }
    int y(int value) { return Math.max(top, Math.min(bottom, value)); }

    /** Focus changes are no longer a reason to hide the reminder. */
    static boolean hide(String focus) { return false; }

    static boolean lockScreen(String focus) {
        if (focus == null) return false;
        String f = focus.toLowerCase(Locale.ROOT);
        return f.contains("lockscreenactivity") || f.contains(".module.lockscreen.")
                || f.contains("keyguard");
    }
}
