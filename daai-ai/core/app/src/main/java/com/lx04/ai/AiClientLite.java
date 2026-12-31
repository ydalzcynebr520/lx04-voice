package com.lx04.ai;

import android.bluetooth.BluetoothAdapter;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.media.AudioManager;
import android.os.BatteryManager;
import android.provider.Settings;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Dependency-free AI client: OpenAI/Magpie compatible, Anthropic, Gemini.
 * Supports function calling (device/system tools + NetEase music + web tools) via AiTools,
 * plus deterministic local fast-paths for common voice commands so they never degrade into
 * "I can't do that" text replies.
 */
public final class AiClientLite {
    private static final String TAG = "DaAiAI";
    private static final int CONNECT_MS = 10000;
    private static final int DEFAULT_READ_MS = 30000;
    private static final int MAX_TOOL_STEPS = 5;
    private static final int MAX_HTTP_RESPONSE_BYTES = 4 * 1024 * 1024;

    public static class Result {
        public boolean ok;
        public String text;
        public String error;
        boolean remember = true;
        int attempted, executed, failed;
        public final List<String> toolsUsed = new ArrayList<>();
        public static Result ok(String t) { Result r = new Result(); r.ok = true; r.text = t; return r; }
        public static Result err(String e) { Result r = new Result(); r.ok = false; r.error = e; return r; }
    }

    public static class ModelsResult {
        public boolean ok;
        public final List<String> models = new ArrayList<>();
        public String error;
    }

    private static class HttpResult {
        int code;
        String body;
        String error;
    }

    private AiClientLite() {}

    // ------------------------------------------------------------------ public API
    /** No-tools plain chat used by the settings "test AI" button. */
    public static Result ask(Cfg s, List<ChatLog.Msg> history, String userText) {
        return askInternal(s, history, userText, null);
    }

    /** Main voice path: deterministic fast-paths + function calling tools when enabled. */
    public static Result ask(Cfg s, List<ChatLog.Msg> history, String userText, Context ctx) {
        return askInternal(s, history, userText, ctx);
    }

    private static Result askInternal(Cfg s, List<ChatLog.Msg> history, String userText, Context ctx) {
        if (s == null) return Result.err("配置为空");
        try {
            if (Thread.currentThread().isInterrupted()) return Result.err("请求已取消");
            if (ctx != null) {
                if (!Cfg.current(ctx, s.revision)) return Result.err("配置已更新");
                Result fast = fastLocal(s, userText, ctx);
                if (fast != null) {
                    DiagLog.i(TAG, "route=local tools=" + fast.toolsUsed.size());
                    return fast;
                }
            }
            if (s.credentialsUnavailable || s.apiKey == null || s.apiKey.trim().isEmpty())
                return Result.err("请先在设置中配置 AI 接口");
            if (s.model == null || s.model.trim().isEmpty()) return Result.err("请先在设置里选择模型");
            boolean pc = mentionsComputer(userText);
            if (pc && ctx != null && !computerStatus(userText))
                return Result.err("语音只支持查询电脑系统状态，其他操作请在电脑端确认。");
            List<AiTools.ToolDef> tools = ctx != null && s.tools ? AiTools.allTools(s, pc) : null;
            if (ctx != null && pc && (tools == null || tools.isEmpty()))
                return Result.err(s.tools && s.mcpEnabled ? "无法获取电脑状态，请检查连接和 MCP 设置。" : "电脑工具已关闭。");
            String proto = proto(s.protocol);
            DiagLog.i(TAG, "route=ai proto=" + proto + " timeout=" + timeoutSec(s) + "s tools="
                    + (tools == null ? 0 : tools.size()));
            Result res;
            if ("anthropic".equals(proto)) res = askAnthropic(s, history, ctx, tools);
            else if ("gemini".equals(proto)) res = askGemini(s, history, ctx, tools);
            else res = askOpenAi(s, history, ctx, tools);
            return res.attempted > 0 ? res : maybeForcedSearch(s, userText, ctx, res);
        } catch (LocalFailure failure) {
            return localFailure(failure.name, failure.getMessage());
        } catch (Throwable t) {
            DiagLog.w(TAG, "ask error " + t.getClass().getSimpleName());
            return Result.err(shortErr(t));
        }
    }

    /**
     * 模型偶尔只凭记忆回答天气/新闻，或接口失败；对明确的实时检索请求强制补一次 web_search，
     * 保证「今天天气」「最新热点」等语音指令一定拿到实时结果。
     */
    private static Result maybeForcedSearch(Cfg s, String userText, Context ctx, Result res) {
        if (ctx == null || !s.tools || !WebSearchTool.shouldForceSearch(userText)) return res;
        if (!Cfg.current(ctx, s.revision) || Thread.currentThread().isInterrupted() || mentionsComputer(userText)
                || (res != null && res.toolsUsed.contains("web_search"))) return res;
        String query = WebSearchTool.extractSearchQuery(userText);
        DiagLog.i(TAG, "model skipped web_search, forcing search");
        String sr = WebSearchTool.search(query, 5);
        if (!WebSearchTool.isUsableResult(sr)) return localFailure("web_search",
                Thread.currentThread().isInterrupted() ? "操作已取消" : "这次没能查到可靠的实时结果，请稍后再试。");
        String reply = searchSummary(sr);
        if (reply == null || reply.trim().isEmpty()) return res;
        Result forced = Result.ok(reply);
        forced.toolsUsed.add("web_search");
        forced.remember = false;
        forced.attempted = forced.executed = 1;
        return forced;
    }

    public static ModelsResult listModels(String protocol, String baseUrl, String apiKey) {
        ModelsResult out = new ModelsResult();
        try {
            String proto = proto(protocol);
            String root = normalizeBase(proto, baseUrl);
            HttpResult r;
            if ("anthropic".equals(proto)) {
                r = request(null, "GET", root + "/models?limit=200", headersAnthropic(apiKey), null);
            } else if ("gemini".equals(proto)) {
                r = request(null, "GET", root + "/models?pageSize=200", headersGemini(apiKey), null);
            } else {
                r = request(null, "GET", root + "/models", headersBearer(apiKey, proto), null);
            }
            if (r.error != null) { out.error = r.error; return out; }
            if (r.code < 200 || r.code >= 300) {
                out.error = "HTTP " + r.code;
                return out;
            }
            JSONObject o = new JSONObject(r.body == null ? "{}" : r.body);
            TreeSet<String> ids = new TreeSet<>();
            JSONArray data = o.optJSONArray("data");
            if (data == null) data = o.optJSONArray("models");
            if (data != null) {
                for (int i = 0; i < data.length(); i++) {
                    Object item = data.opt(i);
                    String id = "";
                    if (item instanceof String) {
                        id = (String) item;
                    } else if (item instanceof JSONObject) {
                        JSONObject jo = (JSONObject) item;
                        id = jo.optString("id", jo.optString("name", jo.optString("model", "")));
                        if ("gemini".equals(proto)) {
                            JSONArray methods = jo.optJSONArray("supportedGenerationMethods");
                            if (methods != null && !methods.toString().contains("generateContent")) continue;
                            if (id.startsWith("models/")) id = id.substring(7);
                        }
                    }
                    id = id.trim();
                    if (!id.isEmpty()) ids.add(id);
                }
            }
            out.models.addAll(ids);
            out.ok = !out.models.isEmpty();
            if (!out.ok) out.error = "接口返回了空模型列表";
            return out;
        } catch (Throwable t) {
            DiagLog.w(TAG, "listModels error " + t.getClass().getSimpleName());
            out.error = shortErr(t);
            return out;
        }
    }

    // ------------------------------------------------------------------ deterministic fast paths
    private static boolean mentionsComputer(String raw) {
        return raw != null && raw.matches("(?i).*(电脑|计算机|windows|codex|\\bpc\\b).*");
    }

    static boolean computerStatus(String raw) {
        return NativeRules.stripLeadingWake(raw).replaceAll("[\\s，。！？,.!?]", "").matches(
                "(?i)(?:请|帮我|麻烦|查看|看看|查一下|查询|显示|告诉我|我的|这台)*(?:电脑|计算机|windows|pc)"
                + "(?:的)?(?:系统)?(?:状态|配置|信息|概况|运行情况)(?:如何|怎么样|是什么|吧|一下)?");
    }

    private static Result fastLocal(Cfg s, String userText, Context ctx) {
        if (s == null || userText == null) return null;
        String raw = userText.trim();
        if (raw.isEmpty() || mentionsComputer(raw)) return null;
        if (Reminders.mentionsReminder(raw)) {
            Result reminder = localReminder(s, raw, ctx);
            if (reminder != null) return reminder;
        }
        // 保守 ASR 语义归一化：修复缺动词、空格、常见同音字（如「连续对话功能」→ 开启连续对话）
        String canon = AsrSemantic.canonical(NativeRules.stripLeadingWake(raw));
        if (AsrSemantic.wantsContinuousOff(canon)) {
            boolean changed = s.continuous;
            if (changed && !Cfg.setContinuous(ctx, s.revision, false)) return Result.err("连续对话开关未保存");
            return localResult("continuous_off", changed
                    ? "好的，连续对话已关闭，下次需要时再喊我。"
                    : "连续对话现在没有开启，需要时说说开启连续对话就可以。");
        }
        if (AsrSemantic.wantsContinuousOn(canon)) {
            boolean changed = !s.continuous;
            if (changed && !Cfg.setContinuous(ctx, s.revision, true)) return Result.err("连续对话开关未保存");
            return localResult("continuous_on", changed
                    ? "好的，连续对话已经开启，接下来你可以直接接着说，不用再喊小爱同学。"
                    : "连续对话已经在进行了，你直接说下一句就好。");
        }
        if (!s.tools || raw.contains("怎么") || raw.contains("如何") || raw.contains("为什么")
                || raw.contains("能不能") || raw.contains("可以吗") || raw.contains("是什么")
                || raw.contains("哪个") || raw.contains("啥")) return null;
        String q = canon.replaceAll("^(小爱同学|小爱|大爱|请|帮我|麻烦|那个|再|把|将|给我)+", "").trim();
        q = q.replaceAll("^[，,。.、:：\\s]+", "").trim();
        q = q.replaceAll("[。.!！?？\\s]+$", "").trim();
        q = q.replaceAll("(一下|吧|呗|啊|呀|嘛|哈)+$", "").trim();
        q = q.replaceAll("[。.!！?？\\s]+$", "").trim();
        if (q.isEmpty()) return null;
        String ql = q.toLowerCase(Locale.ROOT);

        // 本地即时查询：时间 / 日期 / 电量（不经过网络，毫秒级回复）
        if (q.matches("^(现在几点|几点了|现在几点钟|现在什么时间|现在时间|报时|几时了|几点钟了)$")) {
            return localResult("local_time", "现在是 " + new SimpleDateFormat("HH:mm", Locale.CHINA).format(new Date()) + "。");
        }
        if (q.matches("^(今天几号|今天几月几号|今天几月几日|今天日期|今天星期几|今天礼拜几|今天周几|现在几月几号|今天是几号)$")) {
            return localResult("local_date", "今天是 " + new SimpleDateFormat("M月d日 EEEE", Locale.CHINA).format(new Date()) + "。");
        }
        if (q.matches("^(还有多少电|电量多少|剩余电量|电池还有多少|电池电量多少|多少电量|现在电量多少|还有多少电量)$")) {
            return localResult("local_battery", batteryReply(ctx));
        }
        // 相对音量/亮度（「大点声」「小点声」「太亮了」「调暗一点」）
        if (q.matches("^(大点声|大声点|大声一点|声音大一点|声音大点|声音调大|把声音调大|音量增大|音量增加|音量加|调高音量|提高音量|把音量调大|音量调大一点)$")) {
            int cur = streamPercent(ctx, AudioManager.STREAM_MUSIC);
            JSONObject va = intArg("percent", Math.min(100, cur + 15));
            try { va.put("stream", "media"); } catch (Exception ignored) {}
            return localResult("set_volume", speakable(localTool(ctx, s, "set_volume", va)));
        }
        if (q.matches("^(小点声|小声点|小声一点|声音小一点|声音小点|声音调小|把声音调小|音量减小|音量减少|音量减|调低音量|降低音量|把音量调小|音量调小一点)$")) {
            int cur = streamPercent(ctx, AudioManager.STREAM_MUSIC);
            JSONObject va = intArg("percent", Math.max(0, cur - 15));
            try { va.put("stream", "media"); } catch (Exception ignored) {}
            return localResult("set_volume", speakable(localTool(ctx, s, "set_volume", va)));
        }
        if (q.matches("^(静音|静音模式|关闭声音|关闭媒体声音|把声音关掉|把声音关了|声音关掉|不要声音)$")) {
            JSONObject va = intArg("percent", 0);
            try { va.put("stream", "media"); } catch (Exception ignored) {}
            return localResult("set_volume", speakable(localTool(ctx, s, "set_volume", va)));
        }
        if (q.matches("^(亮一点|亮一点吧|调亮|调亮一点|屏幕亮一点|屏幕太暗了|亮度增加|亮度调高|提高亮度)$")) {
            int cur = brightnessPercent(ctx);
            return localResult("set_brightness", speakable(localTool(ctx, s, "set_brightness", intArg("percent", Math.min(100, cur + 15)))));
        }
        if (q.matches("^(暗一点|调暗|调暗一点|屏幕暗一点|屏幕太亮了|屏幕太亮|太亮了|亮度减小|亮度调低|降低亮度)$")) {
            int cur = brightnessPercent(ctx);
            return localResult("set_brightness", speakable(localTool(ctx, s, "set_brightness", intArg("percent", Math.max(0, cur - 15)))));
        }

        // ---- 本地分流：系统开关 / 设置页 / 自动息屏（必须先于“打开XX应用”匹配）----
        if (ql.matches("^(打开|开启|开)\\s*(wifi|wi-fi|wlan|无线网|无线局域网)$")
                || ql.matches("^(把)?(wifi|wi-fi|wlan|无线网|无线局域网)(打开|开启|开)$")) {
            return localResult("set_wifi", speakable(localTool(ctx, s, "set_wifi", boolArg("enabled", true))));
        }
        if (ql.matches("^(关闭|关掉|关)\\s*(wifi|wi-fi|wlan|无线网|无线局域网)$")
                || ql.matches("^(把)?(wifi|wi-fi|wlan|无线网|无线局域网)(关闭|关掉|关)$")) {
            return localResult("set_wifi", speakable(localTool(ctx, s, "set_wifi", boolArg("enabled", false))));
        }
        if (ql.matches("^(打开|开启|开)\\s*蓝牙$") || ql.matches("^(把)?蓝牙(打开|开启|开)$")) {
            return localResult("set_bluetooth", speakable(localTool(ctx, s, "set_bluetooth", boolArg("enabled", true))));
        }
        if (ql.matches("^(关闭|关掉|关)\\s*蓝牙$") || ql.matches("^(把)?蓝牙(关闭|关掉|关)$")) {
            return localResult("set_bluetooth", speakable(localTool(ctx, s, "set_bluetooth", boolArg("enabled", false))));
        }
        if ("打开屏幕".equals(q)) {
            return localResult("screen_power", speakable(localTool(ctx, s, "screen_power", strArg("action", "wake"))));
        }
        if (isSettingsPageCommand(ql)) {
            String page = settingsPageFor(ql);
            if (page != null) {
                String rr = localTool(ctx, s, "open_settings_page", strArg("page", page));
                if (rr != null && rr.startsWith("已")) {
                    return localResult("open_settings_page", "已打开" + settingsPageLabel(page) + "。");
                }
                return localResult("open_settings_page", speakable(rr));
            }
        }
        Matcher st = Pattern.compile("^(?:把)?(?:自动)?(?:息屏|屏幕超时|自动锁屏)(?:时间)?(?:(?:设为|设置为|调到|调成|改为|设置成|设置到|改成|到|为))?(\\d{1,4})\\s*(秒|分钟|分)$").matcher(q);
        if (st.matches()) {
            int num = parseInt(st.group(1), 60);
            int sec = st.group(2).startsWith("分") ? num * 60 : num;
            sec = clamp(sec, 5, 1800);
            String r = localTool(ctx, s, "screen_timeout", intArg("seconds", sec));
            return localResult("screen_timeout", speakable(r));
        }

        // Video / animation: "播放小猪佩奇" / "我想看汪汪队" / "播放动画片" -> iQiyi (before music and open_app).
        String videoQ = VideoBridge.videoQueryFrom(q);
        if (videoQ != null) {
            String vr = localTool(ctx, s, "video_search_play", strArg("query", videoQ));
            return localResult("video_search_play", speakable(vr));
        }

        // Open app: "打开XX" / "启动XX" / "运行XX"
        if (q.startsWith("打开") || q.startsWith("启动") || q.startsWith("运行")) {
            String target = extractOpenTarget(q);
            if (!target.isEmpty() && !target.contains("网页") && !target.contains("网址")
                    && !target.contains("链接") && !target.contains("什么")) {
                String r = localTool(ctx, s, "open_app", strArg("name", target));
                return localResult("open_app", speakable(r));
            }
        }
        Matcher mb = Pattern.compile("^(?:屏幕)?亮度(?:(?:调到|调成|调为|调整为|调整到|设为|设置为|设置成|设置到|设置|到|至|为))?\\s*(\\d{1,3})\\s*[%％]?$").matcher(q);
        if (mb.matches()) {
            int p = clamp(parseInt(mb.group(1), 50), 0, 100);
            return localResult("set_brightness", speakable(localTool(ctx, s, "set_brightness", intArg("percent", p))));
        }
        Matcher mv = Pattern.compile("^(?:媒体)?(?:音量|声音)(?:(?:调到|调成|调为|调整为|调整到|设为|设置为|设置成|设置到|设置|到|至|为))?\\s*(\\d{1,3})\\s*[%％]?$").matcher(q);
        if (mv.matches()) {
            int p = clamp(parseInt(mv.group(1), 50), 0, 100);
            JSONObject va = intArg("percent", p);
            try { va.put("stream", "media"); } catch (Exception ignored) {}
            return localResult("set_volume", speakable(localTool(ctx, s, "set_volume", va)));
        }
        if (q.matches("^(音量最大|最大音量|声音调到最大|音量调到最大|声音最大|调大音量|音量调大)$")) {
            JSONObject va = intArg("percent", 100);
            try { va.put("stream", "media"); } catch (Exception ignored) {}
            return localResult("set_volume", speakable(localTool(ctx, s, "set_volume", va)));
        }
        if (q.matches("^(音量最小|最小音量|声音调到最小|音量调到最小|声音最小)$")) {
            JSONObject va = intArg("percent", 0);
            try { va.put("stream", "media"); } catch (Exception ignored) {}
            return localResult("set_volume", speakable(localTool(ctx, s, "set_volume", va)));
        }
        if (q.matches("^(亮度最大|屏幕最亮|调到最亮|屏幕亮度最大)$")) {
            return localResult("set_brightness", speakable(localTool(ctx, s, "set_brightness", intArg("percent", 100))));
        }
        if (q.matches("^(亮度最小|屏幕最暗|调到最暗|屏幕亮度最小)$")) {
            return localResult("set_brightness", speakable(localTool(ctx, s, "set_brightness", intArg("percent", 0))));
        }
        if (q.matches("^(暂停|暂停播放|停止播放|停止音乐|关闭音乐|关掉音乐|暂停音乐)$")) {
            return localResult("media_control", speakable(localTool(ctx, s, "media_control", strArg("action", "pause"))));
        }
        if (q.matches("^(继续播放|恢复播放|继续放|接着放)$")) {
            return localResult("media_control", speakable(localTool(ctx, s, "media_control", strArg("action", "play"))));
        }
        if (q.matches("^(播放音乐|放音乐|来点音乐|打开音乐播放器|播放歌曲|放首歌|来首歌|听歌|播放我喜欢的音乐|播放我的收藏|我喜欢的音乐|播放喜欢的音乐|播放收藏|放点音乐)$")) {
            // 默认播放网易云手表版「我喜欢的音乐」列表（原厂手表版 BYD 搜索不够稳定，收藏列表最可靠）。
            return localResult("music_search_play", speakable(localTool(ctx, s, "music_search_play", strArg("query", "我喜欢的音乐"))));
        }
        if (q.matches("^(下一首|切歌|下一曲|换一首)$")) {
            return localResult("media_control", speakable(localTool(ctx, s, "media_control", strArg("action", "next"))));
        }
        if (q.matches("^(上一首|上一曲)$")) {
            return localResult("media_control", speakable(localTool(ctx, s, "media_control", strArg("action", "prev"))));
        }
        if (q.matches("^(正在播放什么歌|正在播放什么|现在放的是什么歌|放的是什么歌|当前播放歌曲|正在播放)$")) {
            return localResult("media_control", speakable(localTool(ctx, s, "media_control", strArg("action", "status"))));
        }
        // Music search: "播放周杰伦的晴天" / "听稻香" / "来一首七里香" / "播放戒断"
        Matcher ms = Pattern.compile("^(?:播放一下|播放|放一下|放|听一下|听|来一首|来首|点一首|点首|点歌|搜索播放|搜索并播放|我想听|想听)(?:一下|首|一首|首歌)?\\s*(.+)$").matcher(q);
        if (ms.matches()) {
            String song = ms.group(1).trim();
            song = song.replaceAll("^(歌曲|音乐|歌)\\s*[：:，,]?\\s*", "").trim();
            if (!song.isEmpty()) {
                if (song.matches("^(网易云音乐|网易云|网易云手表版|网易云音乐手表版|音乐播放器|大爱音乐|大爱媒体|媒体|媒体中心|播放器|媒体播放器)$")) {
                    String res = localTool(ctx, s, "open_app", strArg("name", song));
                    return localResult("open_app", speakable(res));
                }
                if (!song.matches("^(视频|视频播放器|本地视频|音乐|歌|歌曲|歌吧|音乐吧|新闻|新闻联播|广播|电台|视频新闻|电影|电视剧|电视|动画|动画片|动漫|综艺|相声|有声书|故事)$")
                        && !song.startsWith("视频") && !song.startsWith("新闻") && !song.startsWith("电影")
                        && !song.startsWith("电视") && !VideoBridge.isVideoPhrase(song)) {
                    String res = localTool(ctx, s, "music_search_play", strArg("query", song));
                    return localResult("music_search_play", speakable(res));
                }
            }
        }
        if (q.matches("^(息屏|关屏|关闭屏幕)$")) {
            return localResult("screen_power", speakable(localTool(ctx, s, "screen_power", strArg("action", "sleep"))));
        }
        if (q.matches("^(亮屏|点亮屏幕)$")) {
            return localResult("screen_power", speakable(localTool(ctx, s, "screen_power", strArg("action", "wake"))));
        }
        // Close app / clean background: "关闭网易云音乐" / "退出当前应用" / "把QQ关掉" / "清理后台"
        if (q.matches("^(清理后台|清理后台程序|清理后台应用|关闭后台程序|关闭所有程序|关闭所有应用|关闭后台应用|一键清理|清理内存|清理运行程序)$")) {
            return localResult("close_all_apps", speakable(localTool(ctx, s, "close_all_apps", new JSONObject())));
        }
        boolean closeVerb = q.matches("^(关闭|关掉|退出|结束|杀掉|杀死|强制停止|停掉)(当前|前台)?(应用|程序|软件)?$")
                || q.matches("^(关闭|关掉|退出|结束|杀掉|杀死|强制停止|停掉).{1,20}$")
                || q.matches("^.{1,20}(关掉|关闭|退出|结束)$");
        if (closeVerb && !q.matches(".*(屏幕|息屏|亮屏|锁屏|蓝牙|无线网|wifi|wi-fi|声音|静音|亮度|连续对话|小爱同学唤醒|闹钟).*")) {
            String r = localTool(ctx, s, "close_app", strArg("name", q));
            return localResult("close_app", speakable(r));
        }
        return null;
    }

    private static Result localReminder(Cfg s, String raw, Context ctx) {
        String q = NativeRules.stripLeadingWake(raw).replaceAll("[\\s，。！？，,!?]+", "")
                .replaceFirst("^(请问|请|帮我|麻烦|给我|把)+", "").replaceFirst("(吧|一下|好吗|可以吗)$", "");
        Reminders.Parsed rem = Reminders.parse(raw);
        if (rem == null && q.matches(".*(怎么|如何|为什么|是什么|原理).*"))
            return localFailure("reminder_skip", "可以说一分钟后提醒我喝水，或查看已有提醒。");
        if (!s.tools) return localFailure("reminders_disabled", "设备工具已关闭，无法操作提醒。");
        if (rem != null) {
            JSONObject args = strArg("message", rem.message);
            try { args.put("trigger_at_ms", rem.triggerAt); }
            catch (Exception e) { return localFailure("reminder_skip", "提醒时间无效，没有设置提醒。"); }
            return localResult("set_reminder", speakable(localTool(ctx, s, "set_reminder", args)));
        }
        if (q.matches(".*(不要|不用|别再|别叫|别提醒|别设).*"))
            return localFailure("reminder_skip", "好的，没有新建或取消提醒。");
        boolean cancel = q.matches("^(取消|删除|清除|清空|关掉|关闭|停止).*")
                || q.matches(".*(提醒|闹钟)(关掉|关闭|取消|删除)$");
        if (cancel && (raw.contains("?") || raw.contains("？") || raw.contains("吗") || raw.contains("请问")))
            return localFailure("reminder_skip", "没有更改提醒，请确认取消操作。");
        if (cancel && q.matches("^(取消|删除|清除|清空|关掉|关闭|停止)(全部|所有)?的?(提醒|闹钟|计时器|倒计时)(全部|所有)?$")) {
            JSONObject args = q.matches(".*(全部|所有|清空).*") ? boolArg("all", true) : new JSONObject();
            return localResult("cancel_reminder", speakable(localTool(ctx, s, "cancel_reminder", args)));
        }
        if (q.matches(".*(查看|查询|有哪些|有没有|还有几个|几点的|几个闹钟|几个提醒|闹钟列表|提醒列表|闹钟吗|提醒吗|设好了吗|设了吗|叫我了吗|提醒我了吗).*")) {
            String list = localTool(ctx, s, "list_reminders", new JSONObject());
            return localResult("list_reminders", speakable(list.replaceAll("ID \\d+：", "")));
        }
        if (cancel) {
            // Resolve only a unique absolute clock match. Relative times drift after scheduling.
            if (q.matches(".*(点|分|秒|小时|[:：]|今天|明天|后天).*")) {
                String time = q.replaceFirst("^(取消|删除|清除|关掉|关闭|停止)", "")
                        .replaceFirst("的?(提醒|闹钟)(关掉|关闭|取消|删除)?$", "");
                Reminders.Parsed at = Reminders.parseClock(time);
                if (at == null)
                    return localFailure("cancel_reminder", "未能确定要取消哪条提醒，请按内容或具体钟点取消。");
                long id = -1;
                for (Reminders.Item it : Reminders.load(ctx)) {
                    if (it.triggerAt / 60000L != at.triggerAt / 60000L) continue;
                    if (id > 0) return localFailure("cancel_reminder", "同一时间有多条提醒，请按内容取消。");
                    id = it.id;
                }
                if (id < 0) return localFailure("cancel_reminder", "这个时间没有待取消的提醒。");
                return localResult("cancel_reminder", speakable(localTool(ctx, s, "cancel_reminder",
                        strArg("id", Long.toString(id)))));
            }
            String query = q.replaceFirst("^(取消|删除|清除|关掉|关闭|停止)", "")
                    .replaceFirst("(关掉|关闭|取消|删除)$", "")
                    .replaceFirst("的?(提醒|闹钟)$", "").replaceFirst("^最近(的)?(一个)?$", "");
            JSONObject args = query.isEmpty() ? new JSONObject() : strArg("query", query);
            return localResult("cancel_reminder", speakable(localTool(ctx, s, "cancel_reminder", args)));
        }
        if (q.matches(".*(每天|每周|每隔|工作日|每日).*"))
            return localFailure("reminder_skip", "目前只支持一次性提醒，没有设置重复闹钟。");
        if (q.matches(".*(叫我|叫醒|提醒我|喊我|定.*闹钟|设.*闹钟|设.*提醒|倒计时|开始计时).*"))
            return localFailure("reminder_skip", "没有设置提醒，请说清未来30天内的时间，例如一分钟后叫我。");
        return localFailure("reminder_skip", "没有更改提醒，请确认时间和操作。");
    }

    private static final class LocalFailure extends RuntimeException {
        final String name;
        LocalFailure(String name, String reason) { super(reason); this.name = name; }
    }

    private static String localTool(Context ctx, Cfg cfg, String name, JSONObject args) {
        AiTools.Outcome outcome = AiTools.run(ctx, cfg, name, args);
        if (!outcome.ok) throw new LocalFailure(name, outcome.text);
        return outcome.text;
    }

    static Result localFailure(String name, String reason) {
        Result r = Result.err(reason);
        r.text = speakable(reason);
        r.remember = false;
        r.toolsUsed.add(name);
        r.attempted = r.failed = 1;
        r.executed = name.endsWith("_skip") || name.endsWith("_disabled") ? 0 : 1;
        return r;
    }

    private static Result localResult(String tool, String reply) {
        Result r = Result.ok(reply);
        r.remember = tool.startsWith("local_") || tool.startsWith("continuous_");
        r.attempted = r.executed = 1;
        r.toolsUsed.add(tool);
        return r;
    }

    private static String batteryReply(Context ctx) {
        try {
            Intent batt = ctx.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (batt != null) {
                int level = batt.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
                int scale = batt.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
                int pct = scale > 0 ? Math.round(level * 100f / scale) : level;
                int status = batt.getIntExtra(BatteryManager.EXTRA_STATUS, 0);
                boolean charging = status == BatteryManager.BATTERY_STATUS_CHARGING
                        || status == BatteryManager.BATTERY_STATUS_FULL;
                return "当前电量 " + pct + "%，" + (charging ? "正在充电。" : "未在充电。");
            }
        } catch (Throwable ignored) {}
        return "暂时读不到电量，请稍后再试。";
    }

    private static int streamPercent(Context ctx, int stream) {
        try {
            AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
            if (am != null) {
                int max = am.getStreamMaxVolume(stream);
                int cur = am.getStreamVolume(stream);
                if (max > 0) return clamp(Math.round(cur * 100f / max), 0, 100);
            }
        } catch (Throwable ignored) {}
        return 50;
    }

    private static int brightnessPercent(Context ctx) {
        try {
            int br = Settings.System.getInt(ctx.getContentResolver(), Settings.System.SCREEN_BRIGHTNESS, -1);
            if (br >= 0) return clamp(Math.round(br * 100f / 255f), 0, 100);
        } catch (Throwable ignored) {}
        return 50;
    }

    private static JSONObject boolArg(String k, boolean v) {
        JSONObject o = new JSONObject();
        try { o.put(k, v); } catch (Exception ignored) {}
        return o;
    }

    private static JSONObject intArg(String k, int v) {
        JSONObject o = new JSONObject();
        try { o.put(k, v); } catch (Exception ignored) {}
        return o;
    }

    private static JSONObject strArg(String k, String v) {
        JSONObject o = new JSONObject();
        try { o.put(k, v); } catch (Exception ignored) {}
        return o;
    }

    private static int parseInt(String s, int def) {
        try { return Integer.parseInt(s); } catch (Throwable t) { return def; }
    }

    private static int clamp(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    private static String speakable(String r) {
        if (r == null) return "";
        String t = r.trim();
        if (t.isEmpty()) return t;
        char last = t.charAt(t.length() - 1);
        if (last == '。' || last == '！' || last == '～' || last == '~' || last == '呀' || last == '啦' || last == '了') return t;
        return t + "。";
    }

    private static boolean isSettingsPageCommand(String ql) {
        if (ql == null || ql.isEmpty()) return false;
        if (ql.matches("^(关闭|关掉|退出|结束|杀掉|强制停止).*")) return false;
        if (ql.matches("^(打开|进入|跳到|去|查看|看看).*")) return true;
        return ql.endsWith("设置") || ql.endsWith("设置页") || ql.endsWith("设置页面") || ql.endsWith("设置界面");
    }

    /** 把“打开XX设置/XX设置页”等常用设置入口映射为系统设置页 ID；不是设置命令时返回 null。 */
    private static String settingsPageLabel(String page) {
        if ("settings".equals(page)) return "系统设置";
        if ("daai".equals(page)) return "大爱设置";
        if ("wifi".equals(page)) return "WLAN 设置";
        if ("bluetooth".equals(page)) return "蓝牙设置";
        if ("sound".equals(page)) return "声音设置";
        if ("display".equals(page)) return "显示设置";
        if ("apps".equals(page)) return "应用管理";
        if ("storage".equals(page)) return "存储设置";
        if ("battery".equals(page)) return "电池设置";
        if ("location".equals(page)) return "位置信息设置";
        if ("date".equals(page)) return "日期和时间设置";
        if ("accessibility".equals(page)) return "无障碍设置";
        if ("home".equals(page)) return "默认桌面设置";
        if ("device_info".equals(page)) return "关于本机";
        return "设置";
    }

    private static String settingsPageFor(String ql) {
        if (ql == null) return null;
        if (ql.matches("^(打开|进入|跳到|去|查看|看看)?(系统)?设置(页|页面|界面)?$")) return "settings";
        if (ql.matches("^(打开|进入|跳到|去|查看|看看)?(大爱|大爱ai|小爱分流|分流)设置(页|页面|界面)?$")) return "daai";
        String s = ql.replaceAll("^(打开|进入|跳到|去|查看|看看)+", "").trim();
        s = s.replaceAll("(?:设置页|设置页面|设置界面|设置|页面|界面)$", "").trim();
        if (s.matches("^(wifi|wi-fi|wlan|无线网|无线局域网)$")) return "wifi";
        if (s.matches("^蓝牙$")) return "bluetooth";
        if (s.matches("^(声音|音量)$")) return "sound";
        if (s.matches("^(显示|屏幕|亮度)$")) return "display";
        if (s.matches("^(应用管理|应用|应用程序)$")) return "apps";
        if (s.matches("^(存储|存储空间|内存)$")) return "storage";
        if (s.matches("^(电池|省电|电池优化)$")) return "battery";
        if (s.matches("^(位置|定位|位置信息)$")) return "location";
        if (s.matches("^(日期时间|时间|日期|时间日期)$")) return "date";
        if (s.matches("^无障碍$")) return "accessibility";
        if (s.matches("^(默认桌面|主屏幕|桌面)$")) return "home";
        if (s.matches("^(关于本机|关于设备|设备信息)$")) return "device_info";
        return null;
    }

    private static String extractOpenTarget(String text) {
        if (text == null) return "";
        String q = text.trim();
        q = q.replaceAll("[。.!！?？\\s]+$", "").trim();
        q = q.replaceAll("^(小爱同学|小爱|大爱|请|帮我|麻烦|那个|再|把|将|给我)+", "").trim();
        q = q.replaceAll("^(打开|启动|运行)(一下|下|个|这个|那个)?", "").trim();
        q = q.replaceAll("(一下|吧|呗|啊|呀|嘛|哈)+$", "").trim();
        if (q.length() > 30) q = q.substring(0, 30);
        return q;
    }

    // ------------------------------------------------------------------ OpenAI / Magpie
    private static Result askOpenAi(Cfg s, List<ChatLog.Msg> history, Context ctx, List<AiTools.ToolDef> tools) throws Exception {
        String root = normalizeBase(proto(s.protocol), s.baseUrl);
        JSONArray msgs = new JSONArray();
        String sys = systemPromptFor(s, ctx, tools);
        if (!sys.isEmpty()) {
            JSONObject so = new JSONObject();
            so.put("role", "system");
            so.put("content", sys);
            msgs.put(so);
        }
        appendHistoryOpenAi(msgs, history);
        boolean toolsOn = tools != null && !tools.isEmpty() && ctx != null;
        Result out = new Result();
        ToolBudget budget = new ToolBudget(readTimeoutMs(s) + 15000L);
        for (int step = 0; step < MAX_TOOL_STEPS; step++) {
            if (Thread.currentThread().isInterrupted()) return Result.err("请求已取消");
            JSONObject body = new JSONObject();
            body.put("model", s.model.trim());
            body.put("messages", msgs);
            body.put("stream", false);
            body.put("max_tokens", effectiveMaxTokens(s));
            body.put("temperature", s.temperature);
            if (toolsOn) {
                body.put("tools", openAiTools(tools));
                body.put("tool_choice", "auto");
            }
            HttpResult r = request(s, "POST", root + "/chat/completions", headersBearer(s.apiKey, s.protocol), body.toString());
            if (toolsOn && step == 0 && looksLikeToolUnsupported(r)) {
                DiagLog.w(TAG, "provider rejected tools, retrying plain: HTTP " + r.code);
                toolsOn = false;
                step--;
                continue;
            }
            if (r.error != null) {
                if (out.executed > 0) return incomplete(out);
                return Result.err(r.error);
            }
            if (r.code < 200 || r.code >= 300) {
                if (out.executed > 0) return incomplete(out);
                return Result.err("HTTP " + r.code);
            }
            JSONObject o = new JSONObject(r.body == null ? "{}" : r.body);
            JSONArray choices = o.optJSONArray("choices");
            if (choices == null || choices.length() == 0) return Result.err("返回格式异常");
            JSONObject c0 = choices.optJSONObject(0);
            JSONObject msg = c0 == null ? null : c0.optJSONObject("message");
            if (msg == null) return Result.err("返回格式异常");
            JSONArray toolCalls = msg.optJSONArray("tool_calls");
            if (toolCalls != null && toolCalls.length() > 0 && ctx != null) {
                JSONObject asst = new JSONObject();
                asst.put("role", "assistant");
                Object content = msg.opt("content");
                asst.put("content", content == null ? JSONObject.NULL : content);
                asst.put("tool_calls", toolCalls);
                msgs.put(asst);
                for (int i = 0; i < toolCalls.length(); i++) {
                    JSONObject tc = toolCalls.optJSONObject(i);
                    if (tc == null) continue;
                    String id = tc.optString("id", "call_" + step + "_" + i);
                    JSONObject fn = tc.optJSONObject("function");
                    String name = fn == null ? "" : fn.optString("name", "");
                    JSONObject args = parseArgs(fn == null ? null : fn.opt("arguments"));
                    if (Thread.currentThread().isInterrupted()) return Result.err("请求已取消");
                    AiTools.Outcome outcome = invokeTool(ctx, s, toolsOn ? tools : null, name, args,
                            callId(tc), budget, out);
                    if (useDirectReply(name, outcome)) return direct(out, outcome);
                    String result = outcome.text;
                    JSONObject tm = new JSONObject();
                    tm.put("role", "tool");
                    tm.put("tool_call_id", id);
                    tm.put("name", name);
                    tm.put("content", modelToolResult(result));
                    msgs.put(tm);
                }
                continue;
            }
            String text = cleanReply(extractContent(msg.opt("content")));
            if (text.isEmpty()) return Result.err("模型返回了空回复");
            out.ok = true;
            out.text = text;
            return out;
        }
        if (out.executed > 0) return incomplete(out);
        return Result.err("工具调用轮数过多，请简化问题");
    }

    private static JSONArray openAiTools(List<AiTools.ToolDef> tools) throws Exception {
        JSONArray arr = new JSONArray();
        for (AiTools.ToolDef t : tools) {
            JSONObject fn = new JSONObject();
            fn.put("name", t.name);
            fn.put("description", t.description == null ? "" : t.description);
            fn.put("parameters", t.schema == null ? new JSONObject() : t.schema);
            JSONObject w = new JSONObject();
            w.put("type", "function");
            w.put("function", fn);
            arr.put(w);
        }
        return arr;
    }

    private static void appendHistoryOpenAi(JSONArray msgs, List<ChatLog.Msg> history) throws Exception {
        if (history == null) return;
        for (ChatLog.Msg m : history) {
            if (m == null || m.text == null || m.text.trim().isEmpty()) continue;
            String role = "assistant".equals(m.role) ? "assistant" : "user";
            JSONObject o = new JSONObject();
            o.put("role", role);
            o.put("content", m.text);
            msgs.put(o);
        }
    }

    private static String extractContent(Object content) {
        if (content == null || content == JSONObject.NULL) return "";
        if (content instanceof String) return (String) content;
        if (content instanceof JSONArray) {
            StringBuilder sb = new StringBuilder();
            JSONArray a = (JSONArray) content;
            for (int i = 0; i < a.length(); i++) {
                Object it = a.opt(i);
                if (it instanceof String) sb.append((String) it);
                else if (it instanceof JSONObject) {
                    JSONObject jo = (JSONObject) it;
                    String t = jo.optString("text", "");
                    if (!t.isEmpty()) sb.append(t);
                }
            }
            return sb.toString();
        }
        return String.valueOf(content);
    }

    private static JSONObject parseArgs(Object raw) {
        if (raw instanceof JSONObject) return (JSONObject) raw;
        if (raw instanceof String) {
            String s = ((String) raw).trim();
            if (s.startsWith("{")) {
                try { return new JSONObject(s); } catch (Throwable ignored) {}
            }
        }
        return raw == null || raw == JSONObject.NULL ? new JSONObject() : null;
    }

    private static String callId(JSONObject call) {
        Object id = call.opt("id");
        return id instanceof String ? (String) id : "";
    }

    static Result incomplete(Result out) {
        out.ok = out.remember = false;
        out.error = out.text = "工具已执行，但未能完成回答，请核对结果。";
        return out;
    }

    static Result direct(Result out, AiTools.Outcome outcome) {
        out.ok = outcome.ok;
        out.remember = false;
        out.text = speakable(SpokenText.prefix(outcome.text, 180));
        if (!out.ok) out.error = out.text;
        return out;
    }

    private static AiTools.Outcome invokeTool(Context ctx, Cfg s, List<AiTools.ToolDef> offered,
                                              String name, JSONObject args, String id, ToolBudget budget, Result out) {
        if (offered == null || args == null || offered.stream().noneMatch(t -> t.name.equals(name))
                || !Cfg.current(ctx, s.revision)) {
            out.attempted++;
            out.failed++;
            return new AiTools.Outcome(false, "本轮没有提供这个工具，操作未执行。");
        }
        AiTools.Outcome outcome = budget.call(id, name, args.toString(), () -> {
            AiTools.Outcome raw = AiTools.run(ctx, s, name, args);
            if (!raw.ok || useDirectReply(name, raw)) return raw;
            String value;
            switch (name) {
                case "device_status":
                case McpClient.STATUS:
                case "web_search":
                case "web_fetch":
                    value = modelToolResult(raw.text);
                    break;
                case "list_reminders":
                case "list_running_apps":
                case "list_apps":
                    value = "查询完成，详细列表仅在本机提供";
                    break;
                default:
                    value = "操作已完成";
            }
            return new AiTools.Outcome(true, value);
        });
        out.remember = false;
        out.attempted = budget.attempts;
        out.executed = budget.executions;
        out.failed = budget.failures;
        if (!out.toolsUsed.contains(name)) out.toolsUsed.add(name);
        return outcome;
    }

    private static boolean useDirectReply(String name, AiTools.Outcome outcome) {
        // Do not repeat side effects or let a follow-up completion invent a success.
        return !outcome.ok || "set_reminder".equals(name) || "cancel_reminder".equals(name)
                || "video_search_play".equals(name) || "music_search_play".equals(name);
    }

    private static boolean looksLikeToolUnsupported(HttpResult r) {
        if (r == null || r.error != null) return false;
        if (r.code != 400 && r.code != 404 && r.code != 422 && r.code != 500 && r.code != 501) return false;
        String b = r.body == null ? "" : r.body.toLowerCase(Locale.ROOT);
        return b.contains("tool") || b.contains("function") || b.contains("unsupported") || b.contains("unknown field");
    }

    // ------------------------------------------------------------------ Anthropic
    private static Result askAnthropic(Cfg s, List<ChatLog.Msg> history, Context ctx, List<AiTools.ToolDef> tools) throws Exception {
        String root = normalizeBase("anthropic", s.baseUrl);
        JSONArray msgs = new JSONArray();
        if (history != null) {
            String lastRole = "";
            JSONObject lastObj = null;
            for (ChatLog.Msg m : history) {
                if (m == null || m.text == null || m.text.trim().isEmpty()) continue;
                String role = "assistant".equals(m.role) ? "assistant" : "user";
                if (role.equals(lastRole) && lastObj != null) {
                    lastObj.put("content", lastObj.optString("content", "") + "\n" + m.text);
                    continue;
                }
                JSONObject o = new JSONObject();
                o.put("role", role);
                o.put("content", m.text);
                msgs.put(o);
                lastRole = role;
                lastObj = o;
            }
        }
        if (msgs.length() == 0) return Result.err("没有可发送的内容");
        boolean toolsOn = tools != null && !tools.isEmpty() && ctx != null;
        Result out = new Result();
        ToolBudget budget = new ToolBudget(readTimeoutMs(s) + 15000L);
        for (int step = 0; step < MAX_TOOL_STEPS; step++) {
            if (Thread.currentThread().isInterrupted()) return Result.err("请求已取消");
            JSONObject body = new JSONObject();
            body.put("model", s.model.trim());
            body.put("max_tokens", effectiveMaxTokens(s));
            String sys = systemPromptFor(s, ctx, tools);
            if (!sys.isEmpty()) body.put("system", sys);
            body.put("temperature", s.temperature);
            body.put("messages", msgs);
            if (toolsOn) body.put("tools", anthropicTools(tools));
            HttpResult r = request(s, "POST", root + "/messages", headersAnthropic(s.apiKey), body.toString());
            if (toolsOn && step == 0 && looksLikeToolUnsupported(r)) {
                DiagLog.w(TAG, "Anthropic rejected tools, retrying plain: HTTP " + r.code);
                toolsOn = false;
                step--;
                continue;
            }
            if (r.error != null) {
                if (out.executed > 0) return incomplete(out);
                return Result.err(r.error);
            }
            if (r.code < 200 || r.code >= 300) {
                if (out.executed > 0) return incomplete(out);
                return Result.err("HTTP " + r.code);
            }
            JSONObject o = new JSONObject(r.body == null ? "{}" : r.body);
            JSONArray content = o.optJSONArray("content");
            StringBuilder sb = new StringBuilder();
            JSONArray toolUses = new JSONArray();
            if (content != null) {
                for (int i = 0; i < content.length(); i++) {
                    JSONObject it = content.optJSONObject(i);
                    if (it == null) continue;
                    String type = it.optString("type", "text");
                    if ("text".equals(type)) {
                        String t = it.optString("text", "");
                        if (!t.isEmpty()) sb.append(t);
                    } else if ("tool_use".equals(type)) {
                        toolUses.put(it);
                    }
                }
            }
            if (toolUses.length() > 0 && ctx != null) {
                JSONObject asst = new JSONObject();
                asst.put("role", "assistant");
                asst.put("content", content);
                msgs.put(asst);
                JSONArray results = new JSONArray();
                for (int i = 0; i < toolUses.length(); i++) {
                    JSONObject tu = toolUses.optJSONObject(i);
                    if (tu == null) continue;
                    String id = tu.optString("id", "toolu_" + step + "_" + i);
                    String name = tu.optString("name", "");
                    JSONObject args = parseArgs(tu.opt("input"));
                    if (Thread.currentThread().isInterrupted()) return Result.err("请求已取消");
                    AiTools.Outcome outcome = invokeTool(ctx, s, toolsOn ? tools : null, name, args,
                            callId(tu), budget, out);
                    if (useDirectReply(name, outcome)) return direct(out, outcome);
                    String result = outcome.text;
                    JSONObject tr = new JSONObject();
                    tr.put("type", "tool_result");
                    tr.put("tool_use_id", id);
                    tr.put("content", modelToolResult(result));
                    results.put(tr);
                }
                JSONObject um = new JSONObject();
                um.put("role", "user");
                um.put("content", results);
                msgs.put(um);
                continue;
            }
            String text = cleanReply(sb.toString());
            if (text.isEmpty()) return Result.err("模型返回了空回复");
            out.ok = true;
            out.text = text;
            return out;
        }
        if (out.executed > 0) return incomplete(out);
        return Result.err("工具调用轮数过多，请简化问题");
    }

    private static JSONArray anthropicTools(List<AiTools.ToolDef> tools) throws Exception {
        JSONArray arr = new JSONArray();
        for (AiTools.ToolDef t : tools) {
            JSONObject o = new JSONObject();
            o.put("name", t.name);
            o.put("description", t.description == null ? "" : t.description);
            o.put("input_schema", t.schema == null ? new JSONObject() : t.schema);
            arr.put(o);
        }
        return arr;
    }

    // ------------------------------------------------------------------ Gemini
    private static Result askGemini(Cfg s, List<ChatLog.Msg> history, Context ctx, List<AiTools.ToolDef> tools) throws Exception {
        String root = normalizeBase("gemini", s.baseUrl);
        JSONArray contents = new JSONArray();
        if (history != null) {
            String lastRole = "";
            JSONArray lastParts = null;
            for (ChatLog.Msg m : history) {
                if (m == null || m.text == null || m.text.trim().isEmpty()) continue;
                String role = "assistant".equals(m.role) ? "model" : "user";
                if (role.equals(lastRole) && lastParts != null) {
                    JSONObject part = new JSONObject();
                    part.put("text", m.text);
                    lastParts.put(part);
                    continue;
                }
                JSONObject o = new JSONObject();
                o.put("role", role);
                JSONArray parts = new JSONArray();
                JSONObject part = new JSONObject();
                part.put("text", m.text);
                parts.put(part);
                o.put("parts", parts);
                contents.put(o);
                lastRole = role;
                lastParts = parts;
            }
        }
        boolean toolsOn = tools != null && !tools.isEmpty() && ctx != null;
        Result out = new Result();
        ToolBudget budget = new ToolBudget(readTimeoutMs(s) + 15000L);
        String modelEnc = urlEnc(s.model.trim());
        String url = root + "/models/" + modelEnc + ":generateContent";
        for (int step = 0; step < MAX_TOOL_STEPS; step++) {
            if (Thread.currentThread().isInterrupted()) return Result.err("请求已取消");
            JSONObject body = new JSONObject();
            String sys = systemPromptFor(s, ctx, tools);
            if (!sys.isEmpty()) {
                JSONObject si = new JSONObject();
                JSONArray sp = new JSONArray();
                JSONObject st = new JSONObject();
                st.put("text", sys);
                sp.put(st);
                si.put("parts", sp);
                body.put("systemInstruction", si);
            }
            JSONObject gc = new JSONObject();
            gc.put("maxOutputTokens", effectiveMaxTokens(s));
            gc.put("temperature", s.temperature);
            body.put("generationConfig", gc);
            body.put("contents", contents);
            if (toolsOn) body.put("tools", geminiTools(tools));
            HttpResult r = request(s, "POST", url, headersGemini(s.apiKey), body.toString());
            if (toolsOn && step == 0 && looksLikeToolUnsupported(r)) {
                DiagLog.w(TAG, "Gemini rejected tools, retrying plain: HTTP " + r.code);
                toolsOn = false;
                step--;
                continue;
            }
            if (r.error != null) {
                if (out.executed > 0) return incomplete(out);
                return Result.err(r.error);
            }
            if (r.code < 200 || r.code >= 300) {
                if (out.executed > 0) return incomplete(out);
                return Result.err("HTTP " + r.code);
            }
            JSONObject o = new JSONObject(r.body == null ? "{}" : r.body);
            JSONArray candidates = o.optJSONArray("candidates");
            if (candidates == null || candidates.length() == 0) {
                JSONObject fb = o.optJSONObject("promptFeedback");
                if (fb != null && fb.has("blockReason")) return Result.err("模型未能生成回复");
                return Result.err("返回中没有 candidates");
            }
            JSONObject c0 = candidates.optJSONObject(0);
            JSONObject content = c0 == null ? null : c0.optJSONObject("content");
            JSONArray parts = content == null ? null : content.optJSONArray("parts");
            JSONArray fnCalls = new JSONArray();
            StringBuilder sb = new StringBuilder();
            if (parts != null) {
                for (int i = 0; i < parts.length(); i++) {
                    JSONObject p = parts.optJSONObject(i);
                    if (p == null) continue;
                    String t = p.optString("text", "");
                    if (!t.isEmpty()) {
                        if (sb.length() > 0) sb.append("\n");
                        sb.append(t);
                    }
                    JSONObject fc = p.optJSONObject("functionCall");
                    if (fc != null) fnCalls.put(fc);
                }
            }
            if (fnCalls.length() > 0 && ctx != null) {
                JSONObject model = new JSONObject();
                model.put("role", "model");
                model.put("parts", parts);
                contents.put(model);
                JSONArray respParts = new JSONArray();
                for (int i = 0; i < fnCalls.length(); i++) {
                    JSONObject fc = fnCalls.optJSONObject(i);
                    if (fc == null) continue;
                    String name = fc.optString("name", "");
                    JSONObject args = parseArgs(fc.opt("args"));
                    if (Thread.currentThread().isInterrupted()) return Result.err("请求已取消");
                    AiTools.Outcome outcome = invokeTool(ctx, s, toolsOn ? tools : null, name, args,
                            callId(fc), budget, out);
                    if (useDirectReply(name, outcome)) return direct(out, outcome);
                    String result = outcome.text;
                    JSONObject fr = new JSONObject();
                    fr.put("name", name);
                    if (fc.has("id")) fr.put("id", fc.opt("id"));
                    JSONObject respObj = new JSONObject();
                    respObj.put("result", modelToolResult(result));
                    fr.put("response", respObj);
                    JSONObject fp = new JSONObject();
                    fp.put("functionResponse", fr);
                    respParts.put(fp);
                }
                JSONObject um = new JSONObject();
                um.put("role", "user");
                um.put("parts", respParts);
                contents.put(um);
                continue;
            }
            String text = cleanReply(sb.toString());
            if (text.isEmpty()) return Result.err("模型返回了空回复");
            out.ok = true;
            out.text = text;
            return out;
        }
        if (out.executed > 0) return incomplete(out);
        return Result.err("工具调用轮数过多，请简化问题");
    }

    private static JSONArray geminiTools(List<AiTools.ToolDef> tools) throws Exception {
        JSONArray decls = new JSONArray();
        for (AiTools.ToolDef t : tools) {
            JSONObject d = new JSONObject();
            d.put("name", t.name);
            d.put("description", t.description == null ? "" : t.description);
            d.put("parameters", sanitizeGeminiSchema(t.schema));
            decls.put(d);
        }
        JSONObject wrapper = new JSONObject();
        wrapper.put("functionDeclarations", decls);
        JSONArray arr = new JSONArray();
        arr.put(wrapper);
        return arr;
    }

    private static JSONObject sanitizeGeminiSchema(JSONObject src) {
        JSONObject out = new JSONObject();
        if (src == null) return out;
        JSONArray names = src.names();
        if (names == null) return out;
        for (int i = 0; i < names.length(); i++) {
            try {
                String k = names.getString(i);
                if (k.startsWith("$") || "additionalProperties".equals(k) || "default".equals(k)) continue;
                Object v = src.opt(k);
                if ("properties".equals(k) && v instanceof JSONObject) {
                    JSONObject props = (JSONObject) v;
                    JSONObject np = new JSONObject();
                    JSONArray pn = props.names();
                    if (pn != null) {
                        for (int j = 0; j < pn.length(); j++) {
                            String pk = pn.getString(j);
                            Object pv = props.opt(pk);
                            if (pv instanceof JSONObject) np.put(pk, sanitizeGeminiSchema((JSONObject) pv));
                        }
                    }
                    out.put(k, np);
                } else if ("items".equals(k) && v instanceof JSONObject) {
                    out.put(k, sanitizeGeminiSchema((JSONObject) v));
                } else if (v instanceof JSONObject) {
                    out.put(k, sanitizeGeminiSchema((JSONObject) v));
                } else {
                    out.put(k, v);
                }
            } catch (Throwable ignored) {}
        }
        return out;
    }

    private static String systemPromptFor(Cfg s, Context ctx, List<AiTools.ToolDef> tools) {
        if (ctx != null && s.tools) return AiTools.augmentSystemPrompt(s, tools);
        return s.systemPrompt == null ? "" : s.systemPrompt.trim();
    }

    private static String modelToolResult(String r) {
        if (r == null) return "";
        String t = r.trim();
        return t.length() > 3000 ? SpokenText.prefix(t, 3000) + "\n…(已截断)" : t;
    }

    private static String searchSummary(String result) {
        if (result == null || result.trim().isEmpty()) return "没有收到执行结果。";
        String trimmed = result.trim();
        if (trimmed.startsWith("实时天气") || trimmed.startsWith("天气预报")) {
            return truncateReply(trimmed.replace('\n', ' '));
        }
        String[] lines = result.split("\n");
        StringBuilder sb = new StringBuilder();
        int items = 0;
        for (String raw : lines) {
            String l = raw.trim();
            if (l.isEmpty() || l.startsWith("联网搜索")) continue;
            if (l.matches("^\\d+\\..*")) {
                if (items > 0) break;
                sb.append(l.replaceFirst("^\\d+\\.\\s*", ""));
                items++;
            } else if (items == 1 && !l.startsWith("http")) {
                sb.append("，").append(l);
                if (sb.length() > 120) break;
            }
        }
        if (sb.length() > 0) return truncateReply("我搜到：" + sb);
        return "已完成搜索，未找到可播报的摘要。";
    }

    private static String truncateReply(String t) {
        if (t == null) return "";
        t = t.trim();
        if (t.isEmpty()) return "";
        if (t.length() > 180) t = SpokenText.prefix(t, 180) + "…";
        char last = t.charAt(t.length() - 1);
        if (last != '。' && last != '！' && last != '？' && last != '…') t += "。";
        return t;
    }

    // ------------------------------------------------------------------ HTTP helpers
    private static int timeoutSec(Cfg s) {
        if (s == null) return DEFAULT_READ_MS / 1000;
        return Math.max(5, Math.min(180, s.aiTimeoutSec));
    }

    private static int readTimeoutMs(Cfg s) {
        if (s == null) return DEFAULT_READ_MS;
        return timeoutSec(s) * 1000;
    }

    private static int connectTimeoutMs(Cfg s) {
        return Math.min(CONNECT_MS, readTimeoutMs(s));
    }

    private static HttpResult request(Cfg s, String method, String url, JSONObject headers, String body) {
        if (Thread.currentThread().isInterrupted()) {
            HttpResult cancelled = new HttpResult();
            cancelled.error = "请求已取消";
            return cancelled;
        }
        HttpResult r = boundedRequest(s, method, url, headers, body);
        if (Thread.currentThread().isInterrupted()) {
            r.error = "请求已取消";
            return r;
        }
        // 连接阶段的偶发失败（Wi-Fi 抖动/短暂丢包）自动重试一次；模型已开始处理后的读超时不重试。
        if (r.code == 0 && r.error != null) {
            String e = r.error.toLowerCase(Locale.ROOT);
            boolean connectFailure = e.contains("failed to connect") || e.contains("unable to resolve")
                    || e.contains("connection refused") || e.contains("connect timed out") || e.contains("network is unreachable");
            if (connectFailure && !Thread.currentThread().isInterrupted()) {
                DiagLog.w(TAG, "connect failed, retrying once");
                try {
                    Thread.sleep(350L);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                    r.error = "请求已取消";
                    return r;
                }
                if (Thread.currentThread().isInterrupted()) {
                    r.error = "请求已取消";
                    return r;
                }
                r = boundedRequest(s, method, url, headers, body);
                if (Thread.currentThread().isInterrupted()) r.error = "请求已取消";
            }
        }
        return r;
    }

    private static HttpResult boundedRequest(Cfg s, String method, String url, JSONObject headers, String body) {
        java.util.concurrent.atomic.AtomicReference<HttpURLConnection> active =
                new java.util.concurrent.atomic.AtomicReference<>();
        try {
            return TimedWork.run(readTimeoutMs(s) + connectTimeoutMs(s),
                    () -> requestOnce(s, method, url, headers, body, active));
        } catch (Exception timeout) {
            HttpURLConnection conn = active.getAndSet(null);
            if (conn != null) conn.disconnect();
            HttpResult failed = new HttpResult();
            failed.error = timeout instanceof java.net.SocketTimeoutException ? "timeout" : "请求已取消或繁忙";
            return failed;
        }
    }

    private static HttpResult requestOnce(Cfg s, String method, String url, JSONObject headers, String body,
                                          java.util.concurrent.atomic.AtomicReference<HttpURLConnection> active) {
        HttpResult out = new HttpResult();
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(url).openConnection();
            active.set(conn);
            TimedWork.check();
            conn.setRequestMethod(method);
            conn.setConnectTimeout(connectTimeoutMs(s));
            conn.setReadTimeout(readTimeoutMs(s));
            conn.setUseCaches(false);
            conn.setInstanceFollowRedirects(false);
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("User-Agent", "DaAiAI/" + BuildConfig.VERSION_NAME);
            if (headers != null) {
                java.util.Iterator<String> it = headers.keys();
                while (it.hasNext()) {
                    String k = it.next();
                    conn.setRequestProperty(k, headers.optString(k, ""));
                }
            }
            if (body != null) {
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                conn.setFixedLengthStreamingMode(bytes.length);
                OutputStream os = conn.getOutputStream();
                try { os.write(bytes); os.flush(); } finally { os.close(); }
            }
            out.code = conn.getResponseCode();
            InputStream is = (out.code >= 200 && out.code < 400) ? conn.getInputStream() : conn.getErrorStream();
            out.body = readAll(is);
            DiagLog.i(TAG, "HTTP " + method + " -> " + out.code);
        } catch (Throwable t) {
            out.error = Thread.currentThread().isInterrupted() ? "请求已取消"
                    : (t instanceof java.net.ConnectException || t instanceof java.net.UnknownHostException)
                    ? "failed to connect" : "网络请求失败 " + t.getClass().getSimpleName();
            DiagLog.w(TAG, "HTTP " + method + " failed " + t.getClass().getSimpleName());
        } finally {
            if (conn != null && active.compareAndSet(conn, null)) conn.disconnect();
        }
        return out;
    }

    private static String readAll(InputStream is) throws Exception {
        if (is == null) return "";
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        int total = 0;
        try {
            while ((n = is.read(buf)) > 0) {
                TimedWork.check();
                total += n;
                if (total > MAX_HTTP_RESPONSE_BYTES) {
                    throw new IOException("AI 接口响应过大");
                }
                bos.write(buf, 0, n);
            }
        } finally {
            try { is.close(); } catch (Throwable ignored) {}
        }
        return new String(bos.toByteArray(), StandardCharsets.UTF_8);
    }

    private static JSONObject headersBearer(String apiKey, String protocol) throws Exception {
        JSONObject h = new JSONObject();
        String key = apiKey == null ? "" : apiKey.trim();
        if (!key.isEmpty()) h.put("Authorization", "Bearer " + key);
        return h;
    }

    static JSONObject headersGemini(String key) throws Exception {
        JSONObject headers = new JSONObject();
        if (key != null && !key.trim().isEmpty()) headers.put("x-goog-api-key", key.trim());
        return headers;
    }

    private static JSONObject headersAnthropic(String apiKey) throws Exception {
        JSONObject h = new JSONObject();
        String key = apiKey == null ? "" : apiKey.trim();
        if (!key.isEmpty()) h.put("x-api-key", key);
        h.put("anthropic-version", "2023-06-01");
        return h;
    }

    private static String proto(String p) {
        String x = p == null ? "" : p.trim().toLowerCase(Locale.ROOT);
        if ("anthropic".equals(x) || "gemini".equals(x) || "magpie".equals(x)) return x;
        return "openai";
    }

    static String normalizeBase(String protocol, String raw) {
        String base = raw == null ? "" : raw.trim();
        if (base.isEmpty()) {
            if ("anthropic".equals(protocol)) base = "https://api.anthropic.com";
            else if ("gemini".equals(protocol)) base = "https://generativelanguage.googleapis.com/v1beta";
            else if ("magpie".equals(protocol)) base = "https://magpie.example.com/v1";
            else base = "https://api.openai.com/v1";
        }
        if (!base.contains("://")) base = "https://" + base;
        if (!base.regionMatches(true, 0, "https://", 0, 8))
            throw new IllegalArgumentException("AI 接口必须使用 HTTPS");
        try {
            URL checked = new URL(base);
            checked.toURI();
            if (checked.getHost().trim().isEmpty() || checked.getPort() == 0 || checked.getPort() > 65535
                    || checked.getUserInfo() != null
                    || checked.getQuery() != null || checked.getRef() != null) {
                throw new IllegalArgumentException("Base URL 缺少主机名");
            }
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Throwable e) {
            throw new IllegalArgumentException("Base URL 格式无效");
        }
        while (base.endsWith("/")) base = base.substring(0, base.length() - 1);
        if (base.endsWith("/chat/completions")) base = base.substring(0, base.length() - "/chat/completions".length());
        if (base.endsWith("/messages")) base = base.substring(0, base.length() - "/messages".length());
        String suffix = "gemini".equals(protocol) ? "/v1beta" : "/v1";
        if (!base.endsWith("/v1") && !base.endsWith("/v1beta")) {
            base = base + suffix;
        }
        return base;
    }

    private static String urlEnc(String s) {
        try { return URLEncoder.encode(s == null ? "" : s, "UTF-8"); }
        catch (Throwable t) { return s == null ? "" : s; }
    }

    private static String cleanReply(String t) {
        if (t == null) return "";
        t = t.replace("\r", "").trim();
        // Models occasionally wrap the whole answer in quotes or markdown fences; strip the wrappers.
        if (t.startsWith("```") && t.endsWith("```") && t.length() > 6) {
            int nl = t.indexOf('\n');
            if (nl > 0) t = t.substring(nl + 1, t.length() - 3).trim();
        }
        return t;
    }

    private static int effectiveMaxTokens(Cfg s) {
        int v = s == null ? 640 : s.maxTokens;
        return Math.max(512, Math.min(1600, v));
    }

    private static String shortErr(Throwable t) {
        return t instanceof IllegalArgumentException ? "请检查接口地址，AI 请求必须使用 HTTPS" : "请求失败，请检查接口设置";
    }
}
