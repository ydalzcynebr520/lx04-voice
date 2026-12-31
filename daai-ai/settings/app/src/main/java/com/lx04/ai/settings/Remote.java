package com.lx04.ai.settings;

import android.content.ContentResolver;
import android.content.Context;
import android.net.Uri;
import android.os.Bundle;

/** Client for the core app's exported ContentProvider (content://com.lx04.ai.cfg). */
public final class Remote {
    public static final Uri URI = Uri.parse("content://com.lx04.ai.cfg");
    public static final String CORE_PKG = "com.lx04.ai";

    public static class Config {
        public String protocol = "openai";
        public String baseUrl = "https://magpie.example.com/v1";
        public String apiKey = "xiaomilx04";
        public String model = "workbuddy-ai/deepseek-v4.1-flash";
        public String systemPrompt = "你是小爱，一个运行在智能闹钟上的语音助手。回答要简短、自然、口语化，一般不超过两句话；不要使用 Markdown、列表或表情符号。";
        public int maxTokens = 640;
        public float temperature = 0.6f;
        public boolean enabled = true;
        public boolean continuous = true;
        public int continuousSeconds = 30;
        public int aiTimeoutSec = 45;
        public boolean tools = true;
        public boolean autoCleanEnabled = true;
        public int autoCleanIdleSeconds = 180;
        public boolean screenScheduleEnabled = true;
        public int screenStandbyStartMinute = 7 * 60;
        public int screenSleepStartMinute = 23 * 60;
        public boolean mcpEnabled = true;
        public String mcpUrl = "http://192.0.2.20:8765/mcp";
        public String mcpToken = "";
    }

    private Remote() {}

    public static Bundle call(Context c, String method, String arg, Bundle extras) {
        try {
            android.content.pm.PackageManager pm = c.getPackageManager();
            android.content.pm.ProviderInfo provider = pm.resolveContentProvider(URI.getAuthority(), 0);
            if (provider == null || !CORE_PKG.equals(provider.packageName)
                    || pm.checkSignatures(c.getPackageName(), CORE_PKG)
                    != android.content.pm.PackageManager.SIGNATURE_MATCH) {
                return error("未找到同签名的大爱AI核心服务");
            }
            ContentResolver r = c.getApplicationContext().getContentResolver();
            Bundle b = r.call(URI, method, arg, extras);
            if (b != null) return b;
            return error("大爱AI核心服务未响应");
        } catch (Throwable t) {
            return error("无法连接大爱AI核心服务：" + t.getMessage());
        }
    }

    public static Bundle error(String msg) {
        Bundle b = new Bundle();
        b.putBoolean("ok", false);
        b.putString("error", msg == null ? "未知错误" : msg);
        return b;
    }

    public static Config readConfig(Bundle b) {
        Config s = new Config();
        if (b == null) return s;
        if (b.containsKey("protocol")) s.protocol = b.getString("protocol", s.protocol);
        if (b.containsKey("baseUrl")) s.baseUrl = b.getString("baseUrl", s.baseUrl);
        if (b.containsKey("apiKey")) s.apiKey = b.getString("apiKey", s.apiKey);
        if (b.containsKey("model")) s.model = b.getString("model", s.model);
        if (b.containsKey("systemPrompt")) s.systemPrompt = b.getString("systemPrompt", s.systemPrompt);
        if (b.containsKey("maxTokens")) s.maxTokens = b.getInt("maxTokens", s.maxTokens);
        if (b.containsKey("temperature")) s.temperature = b.getFloat("temperature", s.temperature);
        if (b.containsKey("enabled")) s.enabled = b.getBoolean("enabled", s.enabled);
        if (b.containsKey("continuous")) s.continuous = b.getBoolean("continuous", s.continuous);
        if (b.containsKey("continuousSeconds")) s.continuousSeconds = b.getInt("continuousSeconds", s.continuousSeconds);
        if (b.containsKey("aiTimeoutSec")) s.aiTimeoutSec = b.getInt("aiTimeoutSec", s.aiTimeoutSec);
        if (b.containsKey("tools")) s.tools = b.getBoolean("tools", s.tools);
        if (b.containsKey("autoCleanEnabled")) s.autoCleanEnabled = b.getBoolean("autoCleanEnabled", s.autoCleanEnabled);
        if (b.containsKey("autoCleanIdleSeconds")) s.autoCleanIdleSeconds = b.getInt("autoCleanIdleSeconds", s.autoCleanIdleSeconds);
        if (b.containsKey("screenScheduleEnabled")) s.screenScheduleEnabled = b.getBoolean("screenScheduleEnabled", s.screenScheduleEnabled);
        if (b.containsKey("screenStandbyStartMinute")) s.screenStandbyStartMinute = b.getInt("screenStandbyStartMinute", s.screenStandbyStartMinute);
        if (b.containsKey("screenSleepStartMinute")) s.screenSleepStartMinute = b.getInt("screenSleepStartMinute", s.screenSleepStartMinute);
        if (b.containsKey("mcpEnabled")) s.mcpEnabled = b.getBoolean("mcpEnabled", s.mcpEnabled);
        if (b.containsKey("mcpUrl")) s.mcpUrl = b.getString("mcpUrl", s.mcpUrl);
        if (b.containsKey("mcpToken")) s.mcpToken = b.getString("mcpToken", s.mcpToken);
        return s;
    }

    public static Bundle toConfigBundle(Config s) {
        Bundle b = new Bundle();
        b.putString("protocol", s.protocol);
        b.putString("baseUrl", s.baseUrl);
        b.putString("apiKey", s.apiKey);
        b.putString("model", s.model);
        b.putString("systemPrompt", s.systemPrompt);
        // No editors for these advanced values. The provider merges omitted keys
        // with its saved configuration, including changes made via adb.
        b.putBoolean("enabled", s.enabled);
        b.putBoolean("continuous", s.continuous);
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
        return b;
    }
}
