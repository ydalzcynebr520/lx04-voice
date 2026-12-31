package com.lx04.ai;

/** Tiny wake-word helpers (all real queries go to the configured AI API; no native skill split). */
public final class NativeRules {
    private NativeRules() {}

    public static boolean isJustWakeWord(String text) {
        if (text == null) return true;
        String t = text.replaceAll("[\\s，。！？、,.!?~]", "");
        return t.isEmpty() || t.equals("小爱同学") || t.equals("小爱") || t.equals("小爱同学你好")
                || t.equals("你好小爱同学") || t.equals("小爱同学在吗");
    }

    public static String stripLeadingWake(String text) {
        if (text == null) return "";
        String t = text.trim();
        String[] wakes = {"小爱同学，", "小爱同学,", "小爱同学 ", "小爱同学", "你好小爱", "小爱 ", "小爱，", "小爱,"};
        boolean changed = true;
        while (changed) {
            changed = false;
            for (String w : wakes) {
                if (t.startsWith(w)) {
                    t = t.substring(w.length()).trim();
                    changed = true;
                }
            }
        }
        return t;
    }
}