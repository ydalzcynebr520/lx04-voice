package com.lx04.ai;

import java.util.Calendar;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 定时屏保待机 / 睡眠模式：只负责时间计算与原厂 MicoLauncher 睡眠模式配置。
 *
 * 调度完全交给原厂 {@code com.xiaomi.micolauncher.module.setting.utils.SleepMode}：
 *  - 原厂从 {@code Settings.Global.mico_sleep_moded} 读取夜间睡眠模式时间；
 *  - 默认 07:00-23:00 为背景屏保待机时段（原厂 BaseMainPage 无操作后自动打开 LockScreenActivity 背景屏保）；
 *  - 其余时间（23:00-次日 07:00）由原厂进入睡眠模式（DarkFragment，不显示背景，不再进入常亮屏保）；
 *  - 本类只生成/校验原厂 JSON 并写入该全局设置，不再自行发送 KEYCODE_WAKEUP / KEYCODE_SLEEP，
 *    也不直接启动 LockScreenActivity，避免覆盖原厂调度。
 */
public final class ScreenSchedule {
    public static final int DEFAULT_STANDBY_START_MINUTE = 7 * 60;
    public static final int DEFAULT_SLEEP_START_MINUTE = 23 * 60;
    public static final int MINUTES_PER_DAY = 24 * 60;

    public static final String STOCK_SETTING_KEY = "mico_sleep_moded";
    public static final int DEFAULT_SLEEP_VOLUME = 25;

    private static final Pattern INT_TS = Pattern.compile("\"ts\"\\s*:\\s*(-?\\d+)");
    private static final Pattern INT_TE = Pattern.compile("\"te\"\\s*:\\s*(-?\\d+)");
    private static final Pattern INT_V = Pattern.compile("\"v\"\\s*:\\s*(-?\\d+)");
    private static final Pattern BOOL_SM = Pattern.compile("\"sm\"\\s*:\\s*(true|false)");
    private static final Pattern BOOL_AU = Pattern.compile("\"au\"\\s*:\\s*(true|false)");
    private static final Pattern BOOL_TSM = Pattern.compile("\"tsm\"\\s*:\\s*(true|false)");
    private static final Pattern BOOL_CS = Pattern.compile("\"cs\"\\s*:\\s*(true|false)");
    private static final Pattern BOOL_WK = Pattern.compile("\"wk\"\\s*:\\s*(true|false)");

    private ScreenSchedule() {}

    /** 原厂 Settings.Global.mico_sleep_moded 的 JSON 字段。 */
    public static final class StockMode {
        public boolean enable;       // sm
        public boolean auto;         // au
        public int timeStart;        // ts：开始睡眠模式（分钟）
        public int timeEnd;          // te：结束睡眠模式（分钟）
        public int volume;           // v
        public boolean timeSleep;    // tsm：定时开启睡眠模式
        public boolean closeScreen;  // cs
        public boolean working;      // wk
    }

    /** 当前设备本地时间的“当天分钟数”（0-1439）。 */
    public static int minuteOfDay(Calendar cal) {
        if (cal == null) cal = Calendar.getInstance();
        return cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE);
    }

    /**
     * 判断某一分钟是否属于屏保待机时段。
     * 若开始时间与休眠开始时间相同，视为全天屏保待机，避免配置错误导致全天黑屏。
     */
    public static boolean isStandby(int minuteOfDay, int standbyStartMinute, int sleepStartMinute) {
        int t = normalize(minuteOfDay);
        int s = normalize(standbyStartMinute);
        int e = normalize(sleepStartMinute);
        if (s == e) return true;
        if (s < e) return t >= s && t < e;
        return t >= s || t < e;
    }

    /** 是否处于原厂夜间睡眠时段（屏保待机时段之外）。 */
    public static boolean isSleepWindow(int minuteOfDay, int standbyStartMinute, int sleepStartMinute) {
        return !isStandby(minuteOfDay, standbyStartMinute, sleepStartMinute);
    }

    /** 解析 HH:MM（兼容 H:mm、HH.mm、HH：mm、HHmm、H）；非法返回 -1。 */
    public static int parseHm(String raw) {
        if (raw == null) return -1;
        String s = raw.trim().replace('：', ':').replace('。', '.').replace('.', ':');
        if (s.isEmpty()) return -1;
        try {
            int h;
            int m;
            if (s.contains(":")) {
                String[] parts = s.split(":");
                if (parts.length != 2) return -1;
                String hs = parts[0].trim();
                String ms = parts[1].trim();
                if (hs.isEmpty() || ms.isEmpty() || hs.length() > 2 || ms.length() > 2) return -1;
                h = Integer.parseInt(hs);
                m = Integer.parseInt(ms);
            } else if (s.matches("\\d{3,4}")) {
                h = Integer.parseInt(s.substring(0, s.length() - 2));
                m = Integer.parseInt(s.substring(s.length() - 2));
            } else if (s.matches("\\d{1,2}")) {
                h = Integer.parseInt(s);
                m = 0;
            } else {
                return -1;
            }
            if (h < 0 || h > 23 || m < 0 || m > 59) return -1;
            return h * 60 + m;
        } catch (Throwable ignored) {
            return -1;
        }
    }

    /** 分钟数格式化为 HH:MM。 */
    public static String formatHm(int minuteOfDay) {
        int m = normalize(minuteOfDay);
        return String.format(Locale.ROOT, "%02d:%02d", m / 60, m % 60);
    }

    /** 解析原厂 mico_sleep_moded JSON；缺失/非法返回 null（按原厂默认处理）。 */
    public static StockMode parseStock(String json) {
        if (json == null) return null;
        String s = json.trim();
        if (s.isEmpty() || "null".equalsIgnoreCase(s) || !s.contains("{")) return null;
        StockMode m = new StockMode();
        m.timeStart = intField(INT_TS, s, -1);
        m.timeEnd = intField(INT_TE, s, -1);
        if (m.timeStart < 0 || m.timeStart >= MINUTES_PER_DAY
                || m.timeEnd < 0 || m.timeEnd >= MINUTES_PER_DAY) return null;
        m.volume = intField(INT_V, s, DEFAULT_SLEEP_VOLUME);
        if (m.volume < 0 || m.volume > 100) m.volume = DEFAULT_SLEEP_VOLUME;
        m.enable = boolField(BOOL_SM, s, false);
        m.auto = boolField(BOOL_AU, s, false);
        m.timeSleep = boolField(BOOL_TSM, s, false);
        m.closeScreen = boolField(BOOL_CS, s, false);
        m.working = boolField(BOOL_WK, s, false);
        return m;
    }

    /**
     * 当前原厂配置是否还需要同步：时间/开关/关闭屏幕开关不一致时总是需要同步；
     * checkRuntimeState 为 true 时（服务启动/保存设置）额外校正当前 sm 睡眠状态，
     * 定时探测传 false，让 23:00 / 07:00 的切换完全由原厂 SleepMode 定时器执行。
     * 注意不比较 au（原厂自动进入/退出时会自行改写）。
     */
    public static boolean needsStockSync(String currentJson, boolean enabled,
                                         int standbyStartMinute, int sleepStartMinute,
                                         int nowMinute, boolean checkRuntimeState) {
        StockMode cur = parseStock(currentJson);
        if (cur == null) return true;
        boolean desiredSleep = enabled && isSleepWindow(nowMinute, standbyStartMinute, sleepStartMinute);
        int ts = normalize(sleepStartMinute);
        int te = normalize(standbyStartMinute);
        if (cur.timeSleep != enabled
                || cur.timeStart != ts
                || cur.timeEnd != te
                || !cur.closeScreen) return true;
        if (checkRuntimeState && cur.enable != desiredSleep) return true;
        return false;
    }

    public static boolean needsStockSync(String currentJson, boolean enabled,
                                         int standbyStartMinute, int sleepStartMinute, int nowMinute) {
        return needsStockSync(currentJson, enabled, standbyStartMinute, sleepStartMinute, nowMinute, true);
    }

    /**
     * 生成要写入原厂 Settings.Global.mico_sleep_moded 的 JSON。
     * 保留原厂睡眠音量；ts=夜间睡眠开始，te=夜间睡眠结束（即白天屏保开始）。
     */
    public static String buildStockJson(String currentJson, boolean enabled,
                                        int standbyStartMinute, int sleepStartMinute, int nowMinute) {
        StockMode cur = parseStock(currentJson);
        int volume = cur != null ? cur.volume : DEFAULT_SLEEP_VOLUME;
        boolean desiredSleep = enabled && isSleepWindow(nowMinute, standbyStartMinute, sleepStartMinute);
        int ts = normalize(sleepStartMinute);
        int te = normalize(standbyStartMinute);
        return "{\"sm\":" + desiredSleep
                + ",\"au\":false"
                + ",\"ts\":" + ts
                + ",\"te\":" + te
                + ",\"v\":" + volume
                + ",\"tsm\":" + enabled
                + ",\"cs\":true"
                + ",\"wk\":false}";
    }

    /** 写入原厂全局设置的 root 命令。 */
    public static String putStockCommand(String json) {
        return "settings put global " + STOCK_SETTING_KEY + " " + shQuote(json);
    }

    private static int intField(Pattern p, String s, int def) {
        Matcher m = p.matcher(s);
        if (!m.find()) return def;
        try { return Integer.parseInt(m.group(1)); } catch (Throwable ignored) { return def; }
    }

    private static boolean boolField(Pattern p, String s, boolean def) {
        Matcher m = p.matcher(s);
        if (!m.find()) return def;
        return "true".equalsIgnoreCase(m.group(1));
    }

    private static String shQuote(String s) {
        if (s == null) return "''";
        return "'" + s.replace("'", "'\\''") + "'";
    }

    private static int normalize(int minuteOfDay) {
        int m = minuteOfDay % MINUTES_PER_DAY;
        if (m < 0) m += MINUTES_PER_DAY;
        return m;
    }
}