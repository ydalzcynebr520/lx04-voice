package com.lx04.ai;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 空闲守护辅助：探测前台页面/电源空闲时间，生成清理与恢复命令。
 *
 * 说明：
 *  - 原厂 MicoLauncher 既提供桌面/待机，也承载小爱语音问答页；只要前台是语音页且大爱 AI
 *    这一轮已经结束，空闲守护会先让原厂小爱停止播报，再回到桌面。
 *  - 第三方应用只要仍在运行（前台或后台进程），都会在长时间无操作后被 force-stop；
 *    正在听歌/看视频（AudioManager 正在播放媒体）或存在语音会话时不会触发。
 *  - 本类不持有 Context，探测和清理命令都通过 RootBridge 在后台线程执行。
 */
public final class IdleGuard {
    public static final int DEFAULT_IDLE_SECONDS = 180;
    public static final int MIN_IDLE_SECONDS = 30;
    public static final int MAX_IDLE_SECONDS = 1800;
    /** 语音会话已结束但小爱语音页仍停留超过该时间，判定为卡住页面并收起。 */
    public static final long VOICE_PAGE_GRACE_MS = 12000L;

    private static final String MICO_PKG = "com.xiaomi.micolauncher";
    private static final String[] PROTECTED_PKGS = {
            "android", "com.android.systemui", "com.android.settings", "com.lx04.ai", "com.lx04.ai.settings", "com.lx04.mic", MICO_PKG,
            "com.sohu.inputmethod.sogou.tv", "com.android.inputmethod.latin"
    };
    /** 设备上以系统应用形式预置的第三方影音/浏览器，即使没有 launcher 入口也纳入清理。 */
    private static final String[] FALLBACK_CLEANUP_PKGS = {
            "com.qiyi.video.speaker", "com.netease.cloudmusic.iot",
            "com.mmbox.browser", "tv.danmaku.bili"
    };
    private static final Pattern COMPONENT = Pattern.compile(
            "([a-zA-Z][a-zA-Z0-9_]*(?:\\.[a-zA-Z0-9_]+)+)/([A-Za-z0-9_.$]+)");
    private static final Pattern PKG_NAME = Pattern.compile("^[a-zA-Z][a-zA-Z0-9_]*(?:\\.[a-zA-Z0-9_]+)+$");

    private IdleGuard() {}

    /** 一次探测的结果（纯数据，便于日志与测试）。 */
    public static final class Snapshot {
        public boolean valid;
        public boolean awake;
        /** 原始 mWakefulness 值（Awake/Asleep/Dozing），供定时屏保/休眠判断。 */
        public String wakefulness = "";
        public long lastUserActivityAt = -1L;
        public long idleMs = -1L;
        public String focusPackage = "";
        public String focusClass = "";
        public String focusedAppPackage = "";
        public String focusedAppClass = "";
        public boolean anr;
        public String anrPackage = "";
        /** 原厂全局设置 mico_sleep_moded 的 JSON 原文（用于校验/同步原厂睡眠模式调度）。 */
        public String stockSleepJson = "";

        public boolean isSuitePage() {
            return protectedPage(focusPackage) || protectedPage(focusedAppPackage);
        }

        private static boolean protectedPage(String pkg) {
            return "com.lx04.ai.settings".equals(pkg) || "com.lx04.mic".equals(pkg)
                    || "com.android.settings".equals(pkg) || "com.android.systemui".equals(pkg);
        }

        public boolean isMico() {
            return MICO_PKG.equals(focusPackage) || MICO_PKG.equals(focusedAppPackage);
        }

        /** 当前 Mico 窗口的类名；优先取 mCurrentFocus，只有焦点不在 Mico 时才回退到 mFocusedApp。 */
        public String micoClass() {
            if (MICO_PKG.equals(focusPackage)) return focusClass == null ? "" : focusClass;
            if (MICO_PKG.equals(focusedAppPackage) && focusedAppClass != null) return focusedAppClass;
            return focusClass == null ? "" : focusClass;
        }

        /** 桌面或原厂待机时钟页，属于正常停留页面。 */
        public boolean isMicoHomeOrLock() {
            String c = micoClass();
            return isHomeComponent(c) || c.contains("LockScreenActivity")
                    || c.toLowerCase(Locale.ROOT).contains(".module.lockscreen.");
        }

        /** 闹钟/计时器/响铃相关页面：避免清理时打断闹钟。 */
        public boolean isMicoAlarmLike() {
            String c = micoClass().toLowerCase(Locale.ROOT);
            return c.contains("alarm") || c.contains("ringing") || c.contains("timer") || c.contains("countdown");
        }

        /** 原厂小爱语音/回答页面（仅匹配已知语音页类名，避免误伤小爱设置、天气等普通页面）。 */
        public boolean isMicoVoicePage() {
            if (!isMico() || isMicoAlarmLike()) return false;
            String c = micoClass().toLowerCase(Locale.ROOT);
            return c.contains("baiketext") || c.contains("baikeimage") || c.contains("baikeactivity")
                    || c.contains("openplatformchat") || c.contains("wakeup") || c.contains("voicechat")
                    || c.contains("aichat") || c.contains("speech");
        }

        public String describe() {
            String pkg = focusPackage == null || focusPackage.isEmpty() ? "?" : focusPackage;
            String cls = focusClass == null || focusClass.isEmpty() ? "?" : focusClass;
            return pkg + "/" + cls;
        }
    }

    /** 单条 root shell 命令：读取电源唤醒/最后用户活动时间与当前焦点窗口。 */
    public static String probeCommand() {
        return "echo __POWER__; dumpsys power 2>/dev/null | grep -E 'mWakefulness=|mLastUserActivityTime=' | head -4; "
                + "echo __WIN__; dumpsys window windows 2>/dev/null | grep -E 'mCurrentFocus|mFocusedApp' | head -3; "
                + "echo __STOCK_SLEEP__; settings get global " + ScreenSchedule.STOCK_SETTING_KEY + " 2>/dev/null";
    }

    /** 解析 probeCommand 输出；纯 Java 方法，uptimeNow 传入 SystemClock.uptimeMillis()。 */
    static Snapshot parse(String out, long uptimeNow) {
        Snapshot s = new Snapshot();
        if (out == null || out.trim().isEmpty()) return s;
        String wakefulness = "";
        String stockSleepJson = "";
        boolean readingStockSleep = false;
        long agoMs = -1L;
        Matcher la = Pattern.compile("mLastUserActivityTime=(\\d+)").matcher(out);
        if (la.find()) {
            try { s.lastUserActivityAt = Long.parseLong(la.group(1)); } catch (Throwable ignored) {}
        }
        Matcher ago = Pattern.compile("\\((\\d+)\\s*ms\\s*ago\\)").matcher(out);
        if (ago.find()) {
            try { agoMs = Long.parseLong(ago.group(1)); } catch (Throwable ignored) {}
        }
        for (String rawLine : out.split("\\r?\\n")) {
            String line = rawLine.trim();
            if (line.isEmpty()) continue;
            if ("__STOCK_SLEEP__".equals(line)) {
                readingStockSleep = true;
                continue;
            }
            if (readingStockSleep) {
                if (stockSleepJson.isEmpty()) stockSleepJson = line;
                continue;
            }
            int wi = line.indexOf("mWakefulness=");
            if (wi >= 0) {
                wakefulness = line.substring(wi + "mWakefulness=".length()).trim();
            }
            if (line.contains("mCurrentFocus=")) {
                parseComponent(line, s, true);
                if (s.focusPackage.isEmpty() && line.contains(MICO_PKG)) {
                    // 原厂悬浮窗可能是无组件名的 Mico 窗口，按 Mico 当前窗口处理。
                    s.focusPackage = MICO_PKG;
                    s.focusClass = "";
                }
            } else if (line.contains("mFocusedApp=")) {
                parseComponent(line, s, false);
            }
        }
        s.wakefulness = wakefulness;
        s.stockSleepJson = stockSleepJson;
        s.awake = "Awake".equalsIgnoreCase(wakefulness);
        s.valid = !wakefulness.isEmpty();
        if (s.lastUserActivityAt > 0) {
            s.idleMs = Math.max(0L, uptimeNow - s.lastUserActivityAt);
        } else if (agoMs >= 0) {
            s.idleMs = agoMs;
        }
        if (s.focusPackage.isEmpty() && !s.focusedAppPackage.isEmpty()) {
            s.focusPackage = s.focusedAppPackage;
            s.focusClass = s.focusedAppClass;
        }
        String lower = out.toLowerCase(Locale.ROOT);
        s.anr = lower.contains("application not responding") || lower.contains("isn't responding")
                || lower.contains("not responding");
        Matcher am = Pattern.compile("(?i)Application Not Responding:?\\s+([a-zA-Z][a-zA-Z0-9_.]+)").matcher(out);
        if (am.find()) s.anrPackage = trimPkg(am.group(1));
        if (s.anrPackage.isEmpty()) {
            Matcher im = Pattern.compile("(?i)([a-zA-Z][a-zA-Z0-9_.]+)\\s+isn't responding").matcher(out);
            if (im.find()) s.anrPackage = trimPkg(im.group(1));
        }
        if (s.anrPackage.isEmpty() && s.anr) s.anrPackage = s.focusedAppPackage;
        return s;
    }

    private static void parseComponent(String line, Snapshot s, boolean current) {
        Matcher m = COMPONENT.matcher(line);
        while (m.find()) {
            String pkg = m.group(1);
            String cls = m.group(2);
            if (!PKG_NAME.matcher(pkg).matches()) continue;
            if (current) {
                if (s.focusPackage.isEmpty()) {
                    s.focusPackage = pkg;
                    s.focusClass = cls;
                }
            } else if (s.focusedAppPackage.isEmpty()) {
                s.focusedAppPackage = pkg;
                s.focusedAppClass = cls;
            }
            return;
        }
    }

    private static boolean isHomeComponent(String cls) {
        String c = cls == null ? "" : cls;
        return c.equals("Launcher") || c.endsWith(".Launcher") || c.endsWith(".MicoLauncher");
    }

    private static String trimPkg(String pkg) {
        String p = pkg == null ? "" : pkg.trim();
        while (p.endsWith(".") || p.endsWith(":")) p = p.substring(0, p.length() - 1);
        return p;
    }

    public static boolean isProtectedPkg(String pkg) {
        if (pkg == null || pkg.isEmpty()) return true;
        if (pkg.startsWith("com.xiaomi.mico.") || pkg.contains("inputmethod") || pkg.endsWith(".ime")) return true;
        for (String p : PROTECTED_PKGS) if (p.equals(pkg)) return true;
        return false;
    }

    public static boolean isStoppablePkg(String pkg) {
        return pkg != null && PKG_NAME.matcher(pkg).matches() && !isProtectedPkg(pkg);
    }

    /** 可被空闲清理的普通前台应用：排除桌面、大爱核心/设置、原厂小爱子服务与输入法。 */
    public static boolean isCleanupTarget(String pkg) {
        if (pkg == null || pkg.isEmpty() || !PKG_NAME.matcher(pkg).matches()) return false;
        return !isProtectedPkg(pkg);
    }

    /** 通过 PackageManager 收集带 launcher 入口的应用，并补充影音/浏览器兜底包名。 */
    public static List<String> cleanupPackages(Context ctx) {
        List<String> out = new ArrayList<>();
        if (ctx != null) {
            try {
                PackageManager pm = ctx.getPackageManager();
                Intent main = new Intent(Intent.ACTION_MAIN);
                main.addCategory(Intent.CATEGORY_LAUNCHER);
                List<ResolveInfo> ris = pm.queryIntentActivities(main, 0);
                if (ris != null) {
                    for (ResolveInfo ri : ris) {
                        if (ri == null || ri.activityInfo == null) continue;
                        if (ri.activityInfo.applicationInfo == null
                                || (ri.activityInfo.applicationInfo.flags & android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0)
                            continue;
                        String pkg = ri.activityInfo.packageName;
                        if (isCleanupTarget(pkg) && !out.contains(pkg)) out.add(pkg);
                    }
                }
            } catch (Throwable ignored) {}
        }
        for (String p : FALLBACK_CLEANUP_PKGS) {
            if (isCleanupTarget(p) && !out.contains(p)) out.add(p);
        }
        return out;
    }

    private static String shQuote(String s) {
        if (s == null) return "''";
        return "'" + s.replace("'", "'\\''") + "'";
    }

    /**
     * 生成清理命令：
     *  - 强制停止所有正在运行的第三方应用（保留大爱核心/设置）；
     *  - 如 goHome 为 true，再发送 HOME 回到原厂桌面/待机；
     *  - extraStopPkg 非空时先强制停止该包（用于 ANR 无响应应用）。
     * 输出 CLOSED=包名 便于日志确认。
     */
    public static String cleanupCommand(boolean goHome, String extraStopPkg, List<String> targets) {
        return cleanupCommand(goHome, extraStopPkg, targets, null);
    }

    static String guarded(Snapshot s, String cmd) {
        if (s == null || !s.awake || s.lastUserActivityAt < 0 || s.focusPackage.isEmpty()
                || s.focusClass.isEmpty()) return "exit 2";
        // Only fixed literals, a numeric uptime and a quoted, parsed component enter this check.
        String guard = "still_idle() { P=$(dumpsys power 2>/dev/null); "
                + "echo \"$P\" | grep -q 'mWakefulness=Awake' && "
                + "echo \"$P\" | grep -Eq 'mLastUserActivityTime=" + s.lastUserActivityAt + "([^0-9]|$)' && "
                + "dumpsys window windows 2>/dev/null | grep -m1 mCurrentFocus | grep -Fq "
                + shQuote(s.focusPackage + "/" + s.focusClass) + "; }; still_idle || exit 2; ";
        return guard + cmd;
    }

    static String cleanupCommand(boolean goHome, String extraStopPkg, List<String> targets, Snapshot snap) {
        StringBuilder sb = new StringBuilder();
        if (isStoppablePkg(extraStopPkg)) {
            sb.append("am force-stop ").append(shQuote(extraStopPkg))
              .append(" 2>/dev/null; echo EXTRA_STOP=").append(extraStopPkg).append("; ");
        }
        sb.append("FG=$(dumpsys window windows 2>/dev/null | grep -m1 mCurrentFocus | sed -n 's/.* u0 \\([a-zA-Z][a-zA-Z0-9_.]*\\)\\/.*/\\1/p'); ");
        sb.append("echo FG=$FG; ");
        if (goHome) sb.append("case \"$FG\" in com.lx04.*|com.android.settings|com.android.systemui|'') exit 0;; esac; ");
        sb.append("for p in");
        boolean any = false;
        if (targets != null) {
            for (String p : targets) {
                if (!isCleanupTarget(p) || (snap != null && (p.equals(snap.focusPackage)
                        || p.equals(snap.focusedAppPackage)))) continue;
                sb.append(' ').append(shQuote(p));
                any = true;
            }
        }
        if (!any) {
            sb.append(" __none__");
        }
        sb.append("; do ");
        sb.append("case \"$p\" in com.lx04.ai|com.lx04.ai.settings|com.lx04.mic|__none__) continue;; esac; ");
        sb.append("if pidof \"$p\" >/dev/null 2>&1 || ps -A 2>/dev/null | grep -q \" $p:\" || [ \"$p\" = \"$FG\" ]; then ");
        if (snap != null) sb.append("still_idle || exit 2; ");
        sb.append("am force-stop \"$p\" 2>/dev/null && echo CLOSED=$p; ");
        sb.append("fi; done; ");
        if (goHome) {
            if (snap != null) sb.append("still_idle || exit 2; ");
            sb.append("dumpsys window windows 2>/dev/null | grep -m1 mCurrentFocus | grep -Fq \" $FG/\" "
                    + "&& input keyevent KEYCODE_HOME && echo HOME_SENT=1; ");
        }
        sb.append("echo CLEAN_DONE=1");
        return snap == null ? sb.toString() : guarded(snap, sb.toString());
    }

    /** 收起卡住的小爱语音页：先 HOME，若焦点仍不在桌面/待机，则显式拉起原厂 Launcher。 */
    public static String recoverVoicePageCommand() {
        return "dumpsys window windows 2>/dev/null | grep -m1 mCurrentFocus | grep -Fq 'com.xiaomi.micolauncher/' || exit 0; "
                + "input keyevent KEYCODE_HOME; sleep 0.35; "
                + "F=$(dumpsys window windows 2>/dev/null | grep -m1 mCurrentFocus); echo AFTER=$F; "
                + "case \"$F\" in "
                + "*com.xiaomi.micolauncher/com.xiaomi.micolauncher.Launcher*|*LockScreenActivity*) ;; "
                + "*com.xiaomi.micolauncher/*) am start -n com.xiaomi.micolauncher/.Launcher >/dev/null 2>&1; echo FALLBACK_LAUNCH=1;; esac";
    }

    /** 再确认无响应应用身份，避免处理过期快照或打断新前台。 */
    public static String anrRecoverCommand(String pkg) {
        if (!isStoppablePkg(pkg)) return "echo ANR_SKIPPED=1";
        return "dumpsys window windows 2>/dev/null | grep -i 'not responding' | grep -Fq "
                + shQuote(pkg) + " && am force-stop " + shQuote(pkg) + " && echo ANR_STOPPED=" + pkg;
    }

    /** 从清理输出里提取被关闭的包名列表。 */
    public static List<String> closedPackages(String out) {
        List<String> list = new ArrayList<>();
        if (out == null) return list;
        for (String rawLine : out.split("\\r?\\n")) {
            String line = rawLine.trim();
            if (line.startsWith("CLOSED=")) {
                String pkg = line.substring("CLOSED=".length()).trim();
                if (!pkg.isEmpty() && !list.contains(pkg)) list.add(pkg);
            }
        }
        return list;
    }
}
