package com.lx04.ai;

import android.content.Context;
import android.content.SharedPreferences;

/** Persisted configuration for the lightweight DaAi AI router. */
public class Cfg {
    private static final String PREF = "daai_ai_cfg";

    public String protocol = "openai";   // openai | magpie | anthropic | gemini
    public String baseUrl = "";
    public String apiKey = "";
    public String model = "";
    long revision;
    String historyScope = "";
    boolean credentialsUnavailable;
    public String systemPrompt = "你是小爱，一个运行在智能闹钟上的语音助手。回答要简短、自然、口语化，一般不超过两句话；不要使用 Markdown、列表或表情符号。";

    public int maxTokens = 640;
    public float temperature = 0.6f;

    public boolean enabled = true;
    public boolean continuous = true;
    public int continuousSeconds = 30;
    /** AI 接口超时（秒），应用到每次模型 HTTP 请求的读取超时；连接超时最多 10 秒。 */
    public int aiTimeoutSec = 45;
    /** Allow the AI to call device/system tools (open apps, volume, web search, NetEase music, ...). */
    public boolean tools = true;

    /** 系统空闲守护：无操作达到 autoCleanIdleSeconds 后自动清理运行应用并退出卡住的页面。 */
    public boolean autoCleanEnabled = true;
    /** 空闲清理等待秒数（30-1800，默认 180 秒）。 */
    public int autoCleanIdleSeconds = IdleGuard.DEFAULT_IDLE_SECONDS;

    /** 定时屏保待机/夜间休眠：默认 07:00-23:00 屏保待机，其余时间休眠。 */
    public boolean screenScheduleEnabled = true;
    /** 每天开始屏保待机的分钟数（0-1439，默认 420 = 07:00）。 */
    public int screenStandbyStartMinute = ScreenSchedule.DEFAULT_STANDBY_START_MINUTE;
    /** 每天开始休眠的分钟数（0-1439，默认 1380 = 23:00）。 */
    public int screenSleepStartMinute = ScreenSchedule.DEFAULT_SLEEP_START_MINUTE;

    /** Windows 电脑 MCP（codex-mcp-http-plugin）：把电脑上的工具以 pc_ 前缀暴露给 AI。 */
    public boolean mcpEnabled = false;
    public String mcpUrl = McpClient.DEFAULT_URL;
    public String mcpToken = "";

    public static synchronized Cfg load(Context c) {
        Cfg s = new Cfg();
        if (c == null) return s;
        SharedPreferences sp = c.getApplicationContext().getSharedPreferences(PREF, Context.MODE_PRIVATE);
        s.protocol = sp.getString("protocol", s.protocol);
        s.baseUrl = sp.getString("baseUrl", s.baseUrl);
        s.revision = sp.getLong("revision", 0);
        s.historyScope = sp.getString("historyScope", "");
        s.model = sp.getString("model", s.model);
        s.systemPrompt = sp.getString("systemPrompt", s.systemPrompt);
        s.maxTokens = sp.getInt("maxTokens", s.maxTokens);
        // Migration: the legacy default 320 tokens was cutting longer replies in half.
        int cfgSchema = sp.getInt("cfgSchema", 1);
        if (cfgSchema < 2) {
            if (s.maxTokens == 320) s.maxTokens = 640;
            commit(sp, sp.edit().putInt("maxTokens", s.maxTokens).putInt("cfgSchema", 2));
        }
        s.temperature = sp.getFloat("temperature", s.temperature);
        s.enabled = sp.getBoolean("enabled", s.enabled);
        s.continuous = sp.getBoolean("continuous", s.continuous);
        s.continuousSeconds = sp.getInt("continuousSeconds", s.continuousSeconds);
        s.aiTimeoutSec = sp.getInt("aiTimeoutSec", s.aiTimeoutSec);
        s.tools = sp.getBoolean("tools", s.tools);
        s.autoCleanEnabled = sp.getBoolean("autoCleanEnabled", s.autoCleanEnabled);
        s.autoCleanIdleSeconds = sp.getInt("autoCleanIdleSeconds", s.autoCleanIdleSeconds);
        s.screenScheduleEnabled = sp.getBoolean("screenScheduleEnabled", s.screenScheduleEnabled);
        s.screenStandbyStartMinute = sp.getInt("screenStandbyStartMinute", s.screenStandbyStartMinute);
        s.screenSleepStartMinute = sp.getInt("screenSleepStartMinute", s.screenSleepStartMinute);
        s.mcpEnabled = sp.getBoolean("mcpEnabled", s.mcpEnabled);
        s.mcpUrl = sp.getString("mcpUrl", s.mcpUrl);
        s.normalize();
        try {
            s.apiKey = CredentialStore.read(sp, "apiKey", s.aiEndpoint());
            s.mcpToken = CredentialStore.read(sp, "mcpToken", s.pcEndpoint());
            if (sp.contains("apiKey") || sp.contains("mcpToken")) {
                String old = sp.getString("apiKey", s.apiKey).trim();
                s.apiKey = CredentialStore.retired(old) ? "" : old;
                s.mcpToken = sp.getString("mcpToken", s.mcpToken).trim();
                SharedPreferences.Editor migration = sp.edit();
                s.writeCredentials(migration);
                if (!commit(sp, migration)) throw new IllegalStateException();
            }
        } catch (Exception unavailable) {
            s.apiKey = s.mcpToken = "";
            s.credentialsUnavailable = true;
            BridgeService.sLastError = "设备密钥不可用，请解锁后重试";
        }
        return s;
    }

    static boolean continuous(Context c) { return prefs(c).getBoolean("continuous", true); }

    /** Voice changes only this preference. Do not overwrite a concurrent settings save. */
    static synchronized boolean setContinuous(Context c, long version, boolean enabled) {
        if (!current(c, version) || Thread.currentThread().isInterrupted() || PcMic.blocked()) return false;
        SharedPreferences sp = prefs(c);
        return sp.getBoolean("continuous", true) == enabled
                || commit(sp, sp.edit().putBoolean("continuous", enabled));
    }

    String aiEndpoint() {
        try { return protocol + "|" + AiClientLite.normalizeBase(protocol, baseUrl); }
        catch (IllegalArgumentException e) { return "invalid|" + protocol + "|" + baseUrl; }
    }

    String pcEndpoint() {
        String url = McpClient.normalizeUrl(mcpUrl);
        return url.isEmpty() ? "invalid|" + mcpUrl : url;
    }

    void bindTo(Cfg previous) {
        normalize();
        if (previous.credentialsUnavailable) throw new IllegalStateException("设备密钥暂不可用");
        if (!aiEndpoint().equals(previous.aiEndpoint()) && apiKey.equals(previous.apiKey)) apiKey = "";
        if (!pcEndpoint().equals(previous.pcEndpoint()) && mcpToken.equals(previous.mcpToken)) mcpToken = "";
        historyScope = previous.historyScope;
        if (!aiEndpoint().equals(previous.aiEndpoint()) || !apiKey.equals(previous.apiKey))
            historyScope = java.util.UUID.randomUUID().toString();
    }

    private void writeCredentials(SharedPreferences.Editor e) throws Exception {
        CredentialStore.write(e, "apiKey", aiEndpoint(), apiKey);
        CredentialStore.write(e, "mcpToken", pcEndpoint(), mcpToken);
    }

    static String scope(Context c) { return prefs(c).getString("historyScope", ""); }

    static synchronized boolean current(Context c, long revision) {
        return prefs(c).getLong("revision", 0) == revision;
    }

    static synchronized boolean applied(Context c, long revision) {
        return prefs(c).getLong("appliedRevision", -1) == revision;
    }

    static synchronized void acknowledge(Context c, long revision) {
        if (current(c, revision) && !applied(c, revision)) {
            SharedPreferences sp = prefs(c);
            if (!commit(sp, sp.edit().putLong("appliedRevision", revision)))
                BridgeService.sLastError = "配置应用状态未保存";
        }
    }

    private static SharedPreferences prefs(Context c) {
        return c.getApplicationContext().getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }

    static synchronized boolean flag(Context c, String name) {
        return prefs(c).getBoolean(name, false);
    }

    // SharedPreferences updates its in-memory snapshot even on I/O failure.
    static boolean commit(SharedPreferences sp, SharedPreferences.Editor edit) {
        java.util.Map<String, ?> old = sp.getAll();
        if (edit.commit()) return true;
        SharedPreferences.Editor rollback = sp.edit().clear();
        for (java.util.Map.Entry<String, ?> entry : old.entrySet()) {
            String key = entry.getKey();
            Object v = entry.getValue();
            if (v instanceof Boolean) rollback.putBoolean(key, (Boolean) v);
            else if (v instanceof String) rollback.putString(key, (String) v);
            else if (v instanceof Integer) rollback.putInt(key, (Integer) v);
            else if (v instanceof Long) rollback.putLong(key, (Long) v);
            else if (v instanceof Float) rollback.putFloat(key, (Float) v);
        }
        rollback.commit();
        return false;
    }

    static synchronized boolean markCurrent(Context c, long version, String name, boolean value) {
        return current(c, version) && mark(c, name, value);
    }

    static synchronized boolean restored(Context c, long version) {
        if (!current(c, version)) return false;
        SharedPreferences sp = prefs(c);
        return commit(sp, sp.edit().putBoolean("labOwned", false).putBoolean("restorePending", false)
                .putBoolean("legacyLabProbe", false));
    }

    static synchronized boolean mark(Context c, String name, boolean value) {
        SharedPreferences sp = prefs(c);
        return sp.getBoolean(name, false) == value || commit(sp, sp.edit().putBoolean(name, value));
    }

    void save(Context c, Cfg previous) {
        if (!current(c, previous.revision)) throw new IllegalStateException("配置已更新");
        bindTo(previous);
        revision = previous.revision + 1;
        SharedPreferences.Editor e = c.getApplicationContext().getSharedPreferences(PREF, Context.MODE_PRIVATE).edit();
        e.putString("protocol", protocol);
        e.putString("baseUrl", baseUrl);
        try {
            if (CredentialStore.retired(apiKey)) throw new IllegalArgumentException();
            writeCredentials(e);
        } catch (Exception unavailable) {
            throw new IllegalStateException("无法安全保存配置");
        }
        e.putLong("revision", revision);
        e.putString("historyScope", historyScope);
        if (screenScheduleEnabled != previous.screenScheduleEnabled
                || (screenScheduleEnabled && (screenStandbyStartMinute != previous.screenStandbyStartMinute
                || screenSleepStartMinute != previous.screenSleepStartMinute)))
            e.putBoolean("schedulePending", true);
        e.putString("model", model);
        e.putString("systemPrompt", systemPrompt);
        e.putInt("maxTokens", maxTokens);
        e.putFloat("temperature", temperature);
        e.putBoolean("enabled", enabled);
        e.putBoolean("continuous", continuous);
        e.putInt("continuousSeconds", continuousSeconds);
        e.putInt("aiTimeoutSec", aiTimeoutSec);
        e.putBoolean("tools", tools);
        e.putBoolean("autoCleanEnabled", autoCleanEnabled);
        e.putInt("autoCleanIdleSeconds", autoCleanIdleSeconds);
        e.putBoolean("screenScheduleEnabled", screenScheduleEnabled);
        e.putInt("screenStandbyStartMinute", screenStandbyStartMinute);
        e.putInt("screenSleepStartMinute", screenSleepStartMinute);
        e.putBoolean("mcpEnabled", mcpEnabled);
        e.putString("mcpUrl", mcpUrl);
        e.putInt("cfgSchema", 2);
        SharedPreferences sp = prefs(c);
        // On an upgrade, disabling the previously enabled intercept can precede its first probe.
        if (!enabled && previous.enabled && !sp.contains("labOwned") && !sp.contains("revision")) {
            e.putBoolean("legacyLabProbe", true);
        }
        if (enabled) e.putBoolean("restorePending", false);
        else if (sp.getBoolean("labOwned", false)) e.putBoolean("restorePending", true);
        if (!commit(sp, e)) throw new IllegalStateException("配置保存失败");
    }

    /** Keep values loaded from old/corrupt preferences inside the ranges the service supports. */
    void normalize() {
        protocol = protocol == null ? "openai" : protocol.trim().toLowerCase(java.util.Locale.ROOT);
        if (!"openai".equals(protocol) && !"magpie".equals(protocol)
                && !"anthropic".equals(protocol) && !"gemini".equals(protocol)) {
            protocol = "openai";
        }
        baseUrl = trimOrEmpty(baseUrl);
        apiKey = trimOrEmpty(apiKey);
        model = trimOrEmpty(model);
        systemPrompt = trimTo(systemPrompt, 8000);
        if (maxTokens < 32) maxTokens = 32;
        if (maxTokens > 4096) maxTokens = 4096;
        if (Float.isNaN(temperature) || Float.isInfinite(temperature)) temperature = 0.6f;
        if (temperature < 0f) temperature = 0f;
        if (temperature > 2f) temperature = 2f;
        if (continuousSeconds < 5) continuousSeconds = 5;
        if (continuousSeconds > 120) continuousSeconds = 120;
        if (aiTimeoutSec < 5) aiTimeoutSec = 5;
        if (aiTimeoutSec > 180) aiTimeoutSec = 180;
        if (autoCleanIdleSeconds < IdleGuard.MIN_IDLE_SECONDS) autoCleanIdleSeconds = IdleGuard.MIN_IDLE_SECONDS;
        if (autoCleanIdleSeconds > IdleGuard.MAX_IDLE_SECONDS) autoCleanIdleSeconds = IdleGuard.MAX_IDLE_SECONDS;
        if (screenStandbyStartMinute < 0 || screenStandbyStartMinute >= ScreenSchedule.MINUTES_PER_DAY) {
            screenStandbyStartMinute = ScreenSchedule.DEFAULT_STANDBY_START_MINUTE;
        }
        if (screenSleepStartMinute < 0 || screenSleepStartMinute >= ScreenSchedule.MINUTES_PER_DAY) {
            screenSleepStartMinute = ScreenSchedule.DEFAULT_SLEEP_START_MINUTE;
        }
        if (screenStandbyStartMinute == screenSleepStartMinute) {
            screenStandbyStartMinute = ScreenSchedule.DEFAULT_STANDBY_START_MINUTE;
            screenSleepStartMinute = ScreenSchedule.DEFAULT_SLEEP_START_MINUTE;
        }
        mcpUrl = trimTo(mcpUrl, 2048);
        mcpToken = trimTo(mcpToken, 4096);
    }

    private static String trimOrEmpty(String value) {
        return value == null ? "" : value.trim();
    }

    private static String trimTo(String value, int max) {
        String s = trimOrEmpty(value);
        return s.length() > max ? s.substring(0, max) : s;
    }
}
