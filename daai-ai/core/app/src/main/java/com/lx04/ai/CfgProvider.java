package com.lx04.ai;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;

import java.util.ArrayList;
import java.util.Calendar;
import java.util.List;

/**
 * Local IPC endpoint for the separate settings app (com.lx04.ai.settings).
 *
 * Why the UI is a separate package: stock MicoLauncher's ThirdPartyAppProxy tracks whichever
 * third-party package becomes the top Activity; when the screen goes off, ScreenOnOffSetup calls
 * quit() -> forceStopPackage(that package). This core package intentionally has NO Activity at
 * all, so Mico can never target it and its foreground service survives screen-off.
 */
public class CfgProvider extends ContentProvider {
    public static final String AUTHORITY = "com.lx04.ai.cfg";
    public static final Uri URI = Uri.parse("content://" + AUTHORITY);

    private static final String[] CONFIG_KEYS = {
            "protocol", "baseUrl", "apiKey", "model", "systemPrompt",
            "maxTokens", "temperature", "enabled", "continuous", "continuousSeconds", "aiTimeoutSec", "tools",
            "autoCleanEnabled", "autoCleanIdleSeconds",
            "screenScheduleEnabled", "screenStandbyStartMinute", "screenSleepStartMinute",
            "mcpEnabled", "mcpUrl", "mcpToken"
    };

    private static final java.util.concurrent.ScheduledExecutorService CONFIG =
            java.util.concurrent.Executors.newSingleThreadScheduledExecutor();

    private static boolean apply(Context c, Cfg s, int retry) {
        if (!Cfg.current(c, s.revision) || (retry > 0 && Cfg.applied(c, s.revision))) return false;
        Intent request = new Intent(c, BridgeService.class).setAction(BridgeService.ACTION_RELOAD)
                .putExtra("revision", s.revision);
        boolean accepted = BridgeService.start(c, request);
        if (retry < 3) CONFIG.schedule(() -> apply(c, s, retry + 1),
                10L << retry, java.util.concurrent.TimeUnit.SECONDS);
        return accepted;
    }

    private static Bundle save(Context c, Bundle extras) {
        Cfg s;
        synchronized (Cfg.class) {
            Cfg previous = Cfg.load(c);
            s = cfgFrom(previous, extras);
            s.save(c, previous);
            McpClient.invalidate();
        }
        boolean accepted = apply(c, s, 0);
        Bundle result = new Bundle();
        result.putBoolean("saved", true);
        result.putBoolean("ok", accepted);
        result.putLong("revision", s.revision);
        result.putBoolean("applyRequested", accepted);
        result.putBoolean("applied", Cfg.applied(c, s.revision));
        if (!accepted) result.putString("error", "配置已保存，服务尚未启动，将重试");
        return result;
    }

    @Override public boolean onCreate() {
        try { DiagLog.init(getContext()); } catch (Throwable ignored) {}
        PcMic.init(getContext());
        return true;
    }

    @Override public Bundle call(String method, String arg, Bundle extras) {
        Bundle out = new Bundle();
        Context c = getContext();
        if (c == null) {
            out.putBoolean("ok", false);
            out.putString("error", "context unavailable");
            return out;
        }
        if (!CallerSecurity.isTrustedCaller(c)) {
            out.putBoolean("ok", false);
            out.putString("error", "拒绝未授权的本地调用");
            DiagLog.w("DaAiAI", "rejected provider caller uid=" + android.os.Binder.getCallingUid()
                    + " method=" + (method == null ? "" : method));
            return out;
        }
        String m = method == null ? "" : method;
        try {
            switch (m) {
                case "ping":
                    out.putBoolean("ok", true);
                    out.putString("version", BuildConfig.VERSION_NAME);
                    break;
                case "getConfig": {
                    Cfg s = Cfg.load(c);
                    out.putBoolean("ok", true);
                    putCfg(out, s);
                    out.putBoolean("credentialsAvailable", !s.credentialsUnavailable);
                    out.putString("dataScope", "联网问答发送当前问题和同一服务账户的近期问答，工具开启时可能附带结果摘要");
                    out.putBoolean("serviceAlive", BridgeService.sRunning);
                    break;
                }
                case "getStatus": {
                    if (!BridgeService.sRunning) PcMic.refresh();
                    out.putBoolean("ok", true);
                    Cfg s = Cfg.load(c);
                    out.putLong("revision", s.revision);
                    out.putBoolean("applied", Cfg.applied(c, s.revision));
                    out.putBoolean("schedulePending", Cfg.flag(c, "schedulePending"));
                    out.putBoolean("powerRowOwned", DuraSpeed.owned(c));
                    out.putBoolean("restorePending", Cfg.flag(c, "restorePending"));
                    out.putBoolean("enabled", s.enabled);
                    out.putBoolean("running", BridgeService.sRunning);
                    out.putBoolean("pcMicHeld", PcMic.gate.blocked());
                    out.putBoolean("pcMicKnown", PcMic.gate.known());
                    out.putBoolean("manuallyStopped", BridgeService.manuallyStopped);
                    out.putBoolean("continuous", s.continuous);
                    out.putBoolean("rootOk", BridgeService.sRootOk);
                    out.putBoolean("labOk", BridgeService.sLabOk);
                    out.putString("status", BridgeService.sStatus);
                    out.putString("micoPid", BridgeService.sMicoPid);
                    out.putString("lastAsr", BridgeService.sLastAsr);
                    out.putString("lastReply", BridgeService.sLastReply);
                    out.putString("lastError", BridgeService.sLastError);
                    TurnTrace.Entry last = BridgeService.TURNS.last();
                    out.putString("lastTurn", last == null ? TurnTrace.EMPTY_SUMMARY : last.summary);
                    out.putBoolean("historyPending", last != null && last.pending);
                    out.putBoolean("historyCommitted", last != null && last.committed);
                    out.putInt("toolAttempts", last == null ? 0 : last.attempts);
                    out.putInt("toolExecutions", last == null ? 0 : last.tools);
                    out.putInt("toolFailures", last == null ? 0 : last.failures);
                    out.putBoolean("lastTurnOk", last != null && last.ok);
                    out.putString("lastTurnReason", last == null ? "" : last.reason);
                    ChatLog.Stats history = ChatLog.stats(c);
                    out.putInt("historyTurns", history.turns);
                    out.putInt("historyBytes", history.bytes);
                    out.putInt("historyMaxBytes", ChatLog.MAX_BYTES);
                    out.putLong("lastUpdateAt", BridgeService.sLastUpdateAt);
                    out.putString("lastIdleClean", BridgeService.sLastIdleClean);
                    out.putLong("lastIdleCleanAt", BridgeService.sLastIdleCleanAt);
                    String phase = BridgeService.sScreenPhase;
                    if (phase == null || phase.isEmpty()) {
                        if (s.screenScheduleEnabled) {
                            boolean standby = ScreenSchedule.isStandby(
                                    ScreenSchedule.minuteOfDay(Calendar.getInstance()),
                                    s.screenStandbyStartMinute, s.screenSleepStartMinute);
                            phase = standby ? "原厂背景屏保" : "原厂睡眠模式";
                        } else {
                            phase = "原厂定时屏保关闭";
                        }
                    }
                    out.putString("screenPhase", phase);
                    out.putBoolean("stockSleeping", BridgeService.sStockSleeping);
                    out.putBoolean("stockScheduleSynced", BridgeService.sStockScheduleSynced);
                    out.putString("lastScreenAction", BridgeService.sLastScreenAction);
                    out.putLong("lastScreenActionAt", BridgeService.sLastScreenActionAt);
                    try { out.putInt("reminderCount", Reminders.load(c).size()); } catch (Throwable ignored) {}
                    break;
                }
                case "setConfig": {
                    out.putBoolean("saved", false);
                    out.putBoolean("applied", false);
                    return CONFIG.submit(() -> save(c, extras)).get();
                }
                case "start": {
                    Intent svc = new Intent(c, BridgeService.class);
                    svc.setAction(BridgeService.ACTION_START);
                    requestService(c, svc);
                    out.putBoolean("ok", true);
                    break;
                }
                case "stop": {
                    Intent svc = new Intent(c, BridgeService.class);
                    svc.setAction(BridgeService.ACTION_STOP);
                    requestService(c, svc);
                    out.putBoolean("ok", true);
                    break;
                }
                case "simulateAsr": {
                    if (PcMic.blocked()) {
                        out.putBoolean("ok", false);
                        out.putString("error", "电脑正在使用麦克风，请在释放后重试");
                        break;
                    }
                    if (!Cfg.load(c).enabled) {
                        out.putBoolean("ok", false);
                        out.putString("error", "拦截已关闭，请先启用拦截");
                        break;
                    }
                    String text = arg;
                    if (text == null && extras != null) text = extras.getString("text");
                    if (text == null || text.trim().isEmpty()) {
                        out.putBoolean("ok", false);
                        out.putString("error", "text empty");
                        break;
                    }
                    Intent svc = new Intent(c, BridgeService.class);
                    svc.setAction(BridgeService.ACTION_SIMULATE);
                    svc.putExtra("text", text.trim());
                    requestService(c, svc);
                    out.putBoolean("ok", true);
                    break;
                }
                case "clearHistory":
                    boolean cleared = ChatLog.clear(c);
                    out.putBoolean("ok", cleared);
                    if (cleared) out.putInt("historyTurns", 0);
                    else out.putString("error", "历史清除未能确认，请检查存储后重试");
                    break;
                case "listModels": {
                    Cfg s = cfgFrom(c, extras);
                    AiClientLite.ModelsResult r = AiClientLite.listModels(s.protocol, s.baseUrl, s.apiKey);
                    out.putBoolean("ok", r.ok);
                    out.putStringArrayList("models", new ArrayList<>(r.models));
                    if (r.error != null) out.putString("error", r.error);
                    break;
                }
                case "testAi": {
                    Cfg s = cfgFrom(c, extras);
                    List<ChatLog.Msg> hist = new ArrayList<>();
                    hist.add(new ChatLog.Msg("user", "你好"));
                    AiClientLite.Result r = AiClientLite.ask(s, hist, "你好");
                    out.putBoolean("ok", r.ok);
                    out.putString("text", r.text == null ? "" : r.text);
                    if (r.error != null) out.putString("error", r.error);
                    break;
                }
                case "testMcp": {
                    Cfg s = cfgFrom(c, extras);
                    McpClient.TestResult r = McpClient.test(s);
                    out.putBoolean("ok", r.ok);
                    out.putString("message", r.message == null ? "" : r.message);
                    out.putStringArrayList("tools", new ArrayList<>(r.tools));
                    if (r.error != null) out.putString("error", r.error);
                    break;
                }
                case "runTool": {
                    // Debug / diagnostics entry: invoke a single AI tool synchronously.
                    String tool = arg == null ? "" : arg.trim();
                    if (tool.isEmpty()) { out.putBoolean("ok", false); out.putString("error", "tool empty"); break; }
                    org.json.JSONObject ja = new org.json.JSONObject();
                    if (extras != null) {
                        for (String k : extras.keySet()) {
                            Object v = extras.get(k);
                            if ("args".equals(k) && v instanceof String) {
                                org.json.JSONObject j = new org.json.JSONObject((String) v);
                                java.util.Iterator<String> it = j.keys();
                                while (it.hasNext()) {
                                    String key = it.next();
                                    ja.put(key, j.opt(key));
                                }
                            } else if (v != null) {
                                ja.put(k, v);
                            }
                        }
                    }
                    Cfg s = Cfg.load(c);
                    AiTools.Outcome result = AiTools.run(c.getApplicationContext(), s, tool, ja);
                    out.putBoolean("ok", result.ok);
                    out.putString("result", result.text);
                    if (!result.ok) out.putString("error", result.text);
                    break;
                }
                default:
                    out.putBoolean("ok", false);
                    out.putString("error", "unknown method: " + m);
                    break;
            }
        } catch (Throwable t) {
            out.putBoolean("ok", false);
            out.putString("error", "setConfig".equals(m) ? "配置未能保存，请检查设备密钥和存储" : "操作未完成，请检查配置");
        }
        return out;
    }

    private static void requestService(Context context, Intent service) {
        if (!BridgeService.start(context, service)) throw new IllegalStateException("无法启动大爱AI前台服务");
    }

    private static void putCfg(Bundle b, Cfg s) {
        b.putString("protocol", s.protocol);
        b.putString("baseUrl", s.baseUrl);
        b.putString("apiKey", s.apiKey);
        b.putString("model", s.model);
        b.putString("systemPrompt", s.systemPrompt);
        b.putInt("maxTokens", s.maxTokens);
        b.putFloat("temperature", s.temperature);
        b.putBoolean("enabled", s.enabled);
        b.putBoolean("continuous", s.continuous);
        b.putInt("continuousSeconds", s.continuousSeconds);
        b.putInt("aiTimeoutSec", s.aiTimeoutSec);
        b.putBoolean("tools", s.tools);
        b.putBoolean("autoCleanEnabled", s.autoCleanEnabled);
        b.putInt("autoCleanIdleSeconds", s.autoCleanIdleSeconds);
        b.putBoolean("screenScheduleEnabled", s.screenScheduleEnabled);
        b.putInt("screenStandbyStartMinute", s.screenStandbyStartMinute);
        b.putInt("screenSleepStartMinute", s.screenSleepStartMinute);
        b.putBoolean("mcpEnabled", s.mcpEnabled);
        b.putString("mcpUrl", s.mcpUrl);
        b.putString("mcpToken", s.mcpToken);
    }

    /** Build a Cfg from bundle values, keeping optional numeric defaults from current config. */
    Cfg cfgFrom(Context c, Bundle b) {
        Cfg previous = Cfg.load(c);
        Cfg merged = cfgFrom(previous, b);
        merged.bindTo(previous);
        return merged;
    }

    private static Cfg cfgFrom(Cfg d, Bundle b) {
        Cfg s = new Cfg();
        s.protocol = b != null && b.containsKey("protocol") ? b.getString("protocol", d.protocol) : d.protocol;
        s.baseUrl = b != null && b.containsKey("baseUrl") ? b.getString("baseUrl", d.baseUrl) : d.baseUrl;
        s.apiKey = b != null && b.containsKey("apiKey") ? b.getString("apiKey", d.apiKey) : d.apiKey;
        s.model = b != null && b.containsKey("model") ? b.getString("model", d.model) : d.model;
        s.systemPrompt = b != null && b.containsKey("systemPrompt") ? b.getString("systemPrompt", d.systemPrompt) : d.systemPrompt;
        s.maxTokens = bundleInt(b, "maxTokens", d.maxTokens);
        s.temperature = b != null && b.containsKey("temperature") ? b.getFloat("temperature", d.temperature) : d.temperature;
        s.enabled = b != null && b.containsKey("enabled") ? b.getBoolean("enabled", d.enabled) : d.enabled;
        s.continuous = b != null && b.containsKey("continuous") ? b.getBoolean("continuous", d.continuous) : d.continuous;
        s.continuousSeconds = bundleInt(b, "continuousSeconds", d.continuousSeconds);
        s.aiTimeoutSec = bundleInt(b, "aiTimeoutSec", d.aiTimeoutSec);
        s.tools = b != null && b.containsKey("tools") ? b.getBoolean("tools", d.tools) : d.tools;
        s.autoCleanEnabled = b != null && b.containsKey("autoCleanEnabled") ? b.getBoolean("autoCleanEnabled", d.autoCleanEnabled) : d.autoCleanEnabled;
        s.autoCleanIdleSeconds = bundleInt(b, "autoCleanIdleSeconds", d.autoCleanIdleSeconds);
        s.screenScheduleEnabled = b != null && b.containsKey("screenScheduleEnabled") ? b.getBoolean("screenScheduleEnabled", d.screenScheduleEnabled) : d.screenScheduleEnabled;
        s.screenStandbyStartMinute = bundleInt(b, "screenStandbyStartMinute", d.screenStandbyStartMinute);
        s.screenSleepStartMinute = bundleInt(b, "screenSleepStartMinute", d.screenSleepStartMinute);
        s.mcpEnabled = b != null && b.containsKey("mcpEnabled") ? b.getBoolean("mcpEnabled", d.mcpEnabled) : d.mcpEnabled;
        s.mcpUrl = b != null && b.containsKey("mcpUrl") ? b.getString("mcpUrl", d.mcpUrl) : d.mcpUrl;
        s.mcpToken = b != null && b.containsKey("mcpToken") ? b.getString("mcpToken", d.mcpToken) : d.mcpToken;
        if (s.protocol == null || s.protocol.trim().isEmpty()) s.protocol = "openai";
        if (s.mcpUrl == null) s.mcpUrl = McpClient.DEFAULT_URL;
        s.mcpUrl = s.mcpUrl.trim();
        if (s.mcpToken == null) s.mcpToken = "";
        s.mcpToken = s.mcpToken.trim();
        if (s.baseUrl == null) s.baseUrl = "";
        if (s.apiKey == null) s.apiKey = "";
        if (s.model == null) s.model = "";
        if (s.systemPrompt == null) s.systemPrompt = "";
        if (s.maxTokens < 32) s.maxTokens = 32;
        if (s.maxTokens > 4096) s.maxTokens = 4096;
        if (s.temperature < 0f) s.temperature = 0f;
        if (s.temperature > 2f) s.temperature = 2f;
        if (s.continuousSeconds < 5) s.continuousSeconds = 5;
        if (s.continuousSeconds > 120) s.continuousSeconds = 120;
        if (s.aiTimeoutSec < 5) s.aiTimeoutSec = 5;
        if (s.aiTimeoutSec > 180) s.aiTimeoutSec = 180;
        if (s.autoCleanIdleSeconds < IdleGuard.MIN_IDLE_SECONDS) s.autoCleanIdleSeconds = IdleGuard.MIN_IDLE_SECONDS;
        if (s.autoCleanIdleSeconds > IdleGuard.MAX_IDLE_SECONDS) s.autoCleanIdleSeconds = IdleGuard.MAX_IDLE_SECONDS;
        if (s.screenStandbyStartMinute < 0 || s.screenStandbyStartMinute >= ScreenSchedule.MINUTES_PER_DAY) {
            s.screenStandbyStartMinute = d.screenStandbyStartMinute;
        }
        if (s.screenSleepStartMinute < 0 || s.screenSleepStartMinute >= ScreenSchedule.MINUTES_PER_DAY) {
            s.screenSleepStartMinute = d.screenSleepStartMinute;
        }
        if (s.screenStandbyStartMinute == s.screenSleepStartMinute) {
            // 开始与休眠时间相同会造成“全天休眠/全天屏保”歧义，回退到已保存的有效配置。
            s.screenStandbyStartMinute = d.screenStandbyStartMinute;
            s.screenSleepStartMinute = d.screenSleepStartMinute;
            if (s.screenStandbyStartMinute == s.screenSleepStartMinute) {
                s.screenStandbyStartMinute = ScreenSchedule.DEFAULT_STANDBY_START_MINUTE;
                s.screenSleepStartMinute = ScreenSchedule.DEFAULT_SLEEP_START_MINUTE;
            }
        }
        return s;
    }

    /** Bundle.getInt 遇到 content CLI 传来的 Long 时会抛类型告警并回退默认值，这里做一次兼容转换。 */
    private static int bundleInt(Bundle b, String key, int def) {
        if (b == null || !b.containsKey(key)) return def;
        Object v = b.get(key);
        if (v instanceof Number) return ((Number) v).intValue();
        if (v instanceof String) {
            try { return Integer.parseInt(((String) v).trim()); } catch (Throwable ignored) {}
        }
        return def;
    }

    @Override public String getType(Uri uri) { return null; }
    @Override public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) { return null; }
    @Override public Uri insert(Uri uri, ContentValues values) { return null; }
    @Override public int delete(Uri uri, String selection, String[] selectionArgs) { return 0; }
    @Override public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) { return 0; }
}
