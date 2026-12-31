package com.lx04.ai;

import android.bluetooth.BluetoothAdapter;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.media.AudioManager;
import android.net.Uri;
import android.net.wifi.WifiManager;
import android.os.BatteryManager;
import android.os.PowerManager;
import android.os.SystemClock;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Local function-calling tools exposed to the AI on the LX04 smart alarm clock.
 * All calls run on the AI worker thread; privileged operations go through RootBridge.execSync.
 */
public final class AiTools {
    public static class ToolDef {
        public String name;
        public String description;
        public JSONObject schema;
    }

    private static final int MAX_SCREEN_W = 800;
    private static final int MAX_SCREEN_H = 480;

    private AiTools() {}

    private static JSONObject obj(Object... kv) {
        JSONObject o = new JSONObject();
        try {
            for (int i = 0; i + 1 < kv.length; i += 2) o.put(String.valueOf(kv[i]), kv[i + 1]);
        } catch (Throwable ignored) {}
        return o;
    }

    private static JSONObject schema(JSONObject props, String... required) {
        JSONObject s = new JSONObject();
        try {
            s.put("type", "object");
            s.put("properties", props == null ? new JSONObject() : props);
            JSONArray req = new JSONArray();
            for (String r : required) req.put(r);
            if (req.length() > 0) s.put("required", req);
        } catch (Throwable ignored) {}
        return s;
    }

    private static JSONObject p(String type, String desc) {
        JSONObject o = new JSONObject();
        try {
            o.put("type", type);
            o.put("description", desc);
        } catch (Throwable ignored) {}
        return o;
    }

    private static ToolDef local(String name, String desc, JSONObject schema) {
        ToolDef t = new ToolDef();
        t.name = name;
        t.description = desc;
        t.schema = schema;
        return t;
    }

    /** Extra system instruction describing the device-control and web tools. */
    static String augmentSystemPrompt(Cfg s, List<ToolDef> tools) {
        StringBuilder sb = new StringBuilder();
        if (s != null && s.systemPrompt != null && !s.systemPrompt.trim().isEmpty()) {
            sb.append(s.systemPrompt.trim()).append("\n");
        }
        boolean pcOnly = tools != null && tools.size() == 1 && McpClient.STATUS.equals(tools.get(0).name);
        if (pcOnly) {
            sb.append("只允许调用 pc_get_system_info 查询电脑系统状态，不接受参数。仅依据实际返回字段作答。\n");
        } else if (s != null && s.tools) {
            sb.append("\n[设备工具] 你是运行在小米 LX04 智能闹钟上的语音助手「小爱」（由大爱AI驱动），可以通过 function calling 调用以下真实工具：\n")
              .append("- 应用与系统：open_app 打开应用，close_app 关闭/强制停止指定应用或当前前台应用，close_all_apps 清理后台应用，list_running_apps 查看正在运行的应用，list_apps 列出应用，device_status 查看电量/屏幕/网络/音量/网易云状态；set_wifi / set_bluetooth 开关无线与蓝牙；set_brightness 调亮度；set_volume 调音量（有防重启安全上限）；screen_key 发系统按键；screen_power 亮屏/息屏；screen_timeout 设置自动息屏；open_settings_page 打开系统设置页；open_url 打开网址。用户说「关闭 XX」「退出 XX」「关掉当前应用」「清理后台」时必须调用 close_app / close_all_apps，不要只回答文字。\n")
              .append("- 音乐统一使用网易云音乐手表版：用户说「播放音乐」「放音乐」「听歌」「播放我喜欢的音乐」「我的收藏」时调用 music_search_play(query=我喜欢的音乐)，默认播放「我喜欢的音乐」列表；用户说「播放/听 XX」「放一首 XX 的歌」「搜索并播放 XX」时也调用 music_search_play(query=歌名，或歌手+歌名)，但网易云手表版不支持搜索，工具会直接改播「我喜欢的音乐」并如实告知；暂停/继续/下一首/上一首/停止/正在播放什么歌调用 media_control。不要回答「放不了音乐」，也不要用其他播放器。\n")
              .append("- 动画片/电影/电视剧/动漫/少儿等视频统一使用爱奇艺：用户说「播放小猪佩奇」「我想看汪汪队」「放动画片」「看XX电影/电视剧」等，必须调用 video_search_play(query=片名，如 小猪佩奇)，不要调用 music_search_play，也不要说只能听歌。只有用户明确说「听歌/放一首歌/播放XX的歌/音乐」时才走网易云音乐。\n")
              .append("- 提醒/闹钟：set_reminder 设置一次性提醒（如「1分钟后叫我」「半小时后提醒我喝水」「明天早上7点叫我」），list_reminders 查看已有提醒，cancel_reminder 取消提醒。用户要求稍后叫醒/提醒/定闹钟时，必须调用 set_reminder，绝不能只回复「好的，1分钟后叫你」而不调用工具；调用后根据工具返回结果简短确认。\n")
              .append("- 联网工具：web_search 搜索实时信息/新闻/天气/百科（自动取实时天气、热点新闻和最新网页结果），web_fetch 抓取网页正文。用户问天气、气温、新闻、热点、最新消息、汇率、比分等实时或不确定的信息时，必须先调用 web_search，再根据结果用口语简短回答，绝不能凭记忆直接回答。\n")
              .append("规则：只要用户要求操作设备、设置提醒、播放音乐或查询实时信息，就必须直接调用对应工具，绝不能在未调用工具时声称已完成或只说做不到；工具返回后用简短、自然、口语化的中文回答，一般一到两句、尽量不超过 60 字，避免长篇大论被语音截断。\n");
        }
        try {
            String now = new SimpleDateFormat("yyyy-MM-dd HH:mm EEEE", Locale.CHINA).format(new Date());
            sb.append("[当前时间] ").append(now).append("\n");
        } catch (Throwable ignored) {}
        return sb.toString();
    }

    static List<ToolDef> allTools(Cfg s, boolean includePc) {
        List<ToolDef> out = new ArrayList<>();
        if (s == null || !s.tools) return out;
        if (includePc) return McpClient.toolDefs(s);

        out.add(local("open_app", "打开设备上的应用。name 传应用名称（如 网易云音乐、大爱设置、设置、桌面）或包名。",
                schema(obj("name", p("string", "应用名称或包名")), "name")));
        out.add(local("close_app", "关闭/强制停止设备上的应用。name 传应用名称或包名；传「当前」「前台」「这个」或留空表示关闭当前前台应用（会保护小爱桌面和大爱AI核心服务）。",
                schema(obj("name", p("string", "应用名称、包名，或 当前/前台")), new String[0])));
        out.add(local("close_all_apps", "清理后台：强制停止所有正在运行的第三方应用（保留小爱桌面、大爱AI核心与设置）。",
                schema(new JSONObject())));
        out.add(local("list_running_apps", "查看当前正在运行的应用和前台应用。",
                schema(new JSONObject())));
        out.add(local("list_apps", "列出设备上可打开的应用名称和包名。", schema(new JSONObject())));
        out.add(local("device_status", "查看电量、存储、运行时长、屏幕、Wi-Fi/IP、蓝牙、亮度、音量、当前前台应用与网易云播放状态。",
                schema(new JSONObject())));
        out.add(local("set_wifi", "打开或关闭 Wi-Fi。",
                schema(obj("enabled", p("boolean", "true 打开，false 关闭")), "enabled")));
        out.add(local("set_bluetooth", "打开或关闭蓝牙。",
                schema(obj("enabled", p("boolean", "true 打开，false 关闭")), "enabled")));
        out.add(local("set_brightness", "设置屏幕亮度（0-100 百分比）。",
                schema(obj("percent", p("integer", "亮度百分比 0-100")), "percent")));
        out.add(local("set_volume", "设置音量（0-100 百分比，媒体音量最高会限制在 70% 防止设备重启）。可指定音频流 media/ring/alarm/call/notification，默认 media。",
                schema(obj("percent", p("integer", "音量百分比 0-100"),
                        "stream", p("string", "media|ring|alarm|call|notification，默认 media")), "percent")));
        out.add(local("media_control", "控制网易云音乐播放：play / pause / toggle / next / prev / stop / status。播放音乐统一走 music_search_play；暂停、继续、下一首、上一首、停止、正在放什么歌时调用 media_control。",
                schema(obj("action", p("string", "play|pause|toggle|next|prev|stop|status")), "action")));
        out.add(local("music_search_play", "播放网易云音乐。用户说「播放音乐/放音乐/听歌/我喜欢的音乐」时 query 传「我喜欢的音乐」（默认播放我喜欢的音乐列表）；用户说「播放/听 XX」「搜索并播放 XX」时 query 传具体歌名或「歌手 歌名」；手表版不支持搜索，会直接播放「我喜欢的音乐」并返回说明。注意：动画片/电影/电视剧/小猪佩奇等视频内容不要用这个工具，改用 video_search_play。",
                schema(obj("query", p("string", "我喜欢的音乐，或 歌名 / 歌手+歌名，例如 周杰伦的晴天 / 稻香 / 戒断")), "query")));
        out.add(local("video_search_play", "用爱奇艺搜索并播放动画片、电影、电视剧、动漫、少儿等视频内容。用户说「播放小猪佩奇」「我想看汪汪队」「放动画片」「看XX电影/电视剧」时调用，query 传片名（例如 小猪佩奇）；纯音乐/歌曲不要用这个工具，改用 music_search_play。",
                schema(obj("query", p("string", "视频/动画片名，例如 小猪佩奇 / 汪汪队 / 西游记")), "query")));
        out.add(local("set_reminder", "设置一次性语音提醒/闹钟，到点会亮屏、响提示音并用小爱语音提醒。用户说「X分钟后叫我」「X小时后提醒我...」「明天早上7点叫我」时必须调用，不能只回复文字。优先从用户话里换算并传 delay_seconds，或者传 time/hour+minute。",
                schema(obj(
                        "delay_seconds", p("integer", "多少秒后提醒，例如 1分钟=60"),
                        "minutes", p("number", "多少分钟后提醒，可为小数，例如 0.5 表示30秒"),
                        "time", p("string", "绝对时间，格式 HH:mm，或中文如 明天早上7点 / 今晚8点半"),
                        "hour", p("integer", "绝对时间的小时 0-23"),
                        "minute", p("integer", "绝对时间的分钟 0-59，默认 0"),
                        "message", p("string", "提醒内容，如 该起床了 / 喝水 / 吃药")),
                        "message")));
        out.add(local("list_reminders", "查看当前已设置但尚未触发的提醒和闹钟。",
                schema(new JSONObject())));
        out.add(local("cancel_reminder", "取消提醒/闹钟。可传 id、query（按提醒内容匹配）或 all=true 取消全部；不传时取消最近的一个提醒。",
                schema(obj(
                        "id", p("integer", "提醒 ID"),
                        "query", p("string", "按提醒内容/关键字匹配取消"),
                        "all", p("boolean", "true 取消全部提醒")))));
        out.add(local("web_search", "联网搜索最新信息，返回标题、摘要和链接。",
                schema(obj("query", p("string", "搜索关键词"),
                        "count", p("integer", "返回条数 1-10，默认 5")), "query")));
        out.add(local("web_fetch", "抓取 http/https 网页并提取标题和正文纯文本。",
                schema(obj("url", p("string", "网页 URL")), "url")));
        out.add(local("open_url", "用浏览器打开一个 http/https 网址。",
                schema(obj("url", p("string", "完整网址")), "url")));
        out.add(local("screen_key", "发送系统按键：home / back / power / enter / up / down / left / right / menu / del / search / app_switch。",
                schema(obj("key", p("string", "按键名")), "key")));
        out.add(local("screen_power", "控制屏幕亮灭：wake 点亮 / sleep 息屏 / toggle 切换。",
                schema(obj("action", p("string", "wake|sleep|toggle")), "action")));
        out.add(local("screen_timeout", "设置自动息屏时间（秒，5-1800）。",
                schema(obj("seconds", p("integer", "自动息屏秒数 5-1800")), "seconds")));
        out.add(local("open_settings_page", "通过 root 直接打开系统设置指定页面：wifi / bluetooth / sound / display / apps / storage / battery / location / date / accessibility / home / device_info / settings / daai。",
                schema(obj("page", p("string", "设置页标识")), "page")));
        return out;
    }

    static final class Outcome {
        final boolean ok;
        final String text;

        Outcome(boolean ok, String text) {
            this.ok = ok;
            this.text = text;
        }
    }

    /** A speakable failure, kept distinct from successful text all the way to IPC and TTS. */
    static final class Failure extends RuntimeException {
        Failure(String message) { super(message); }
    }

    public static String execute(Context ctx, Cfg s, String name, JSONObject args) {
        return run(ctx, s, name, args).text;
    }

    static Outcome run(Context ctx, Cfg s, String name, JSONObject args) {
        try {
            String value = dispatch(ctx, s, name, args);
            if (value == null || value.trim().isEmpty()) return new Outcome(false, "工具未返回结果");
            if ("web_search".equals(name) && !WebSearchTool.isUsableResult(value))
                return new Outcome(false, "这次未查到可靠的搜索结果");
            return new Outcome(true, value);
        } catch (Failure e) {
            String message = e.getMessage();
            if (message == null || message.length() > 120 || message.contains("/") || message.contains("\\")
                    || message.contains("@") || message.contains("\n") || message.contains("「"))
                message = "工具未能完成操作，请检查设置";
            return new Outcome(false, message);
        } catch (Exception e) {
            return new Outcome(false, e instanceof java.net.SocketTimeoutException
                    ? "操作超时，未确认执行结果" : "工具执行失败，请稍后再试");
        }
    }

    private static String dispatch(Context ctx, Cfg s, String name, JSONObject args) throws Exception {
        if (Thread.currentThread().isInterrupted()) throw new Failure("操作已取消");
        if (args == null) throw new Failure("工具参数格式无效");
        if (PcMic.blocked() && name != null && (name.equals("media_control") || name.endsWith("_play")
                || name.equals("set_volume") || name.equals("set_wifi") || name.equals("set_bluetooth")
                || name.equals("close_all_apps") || name.equals("close_app") || name.equals("open_app")))
            throw new Failure("电脑占用麦克风，暂缓设备操作");
        if (s != null && !s.tools) throw new Failure("设备工具已在设置中关闭");
        if (ctx == null) throw new Failure("上下文不可用");
        if (("set_wifi".equals(name) || "set_bluetooth".equals(name))
                && !args.optString("enabled", "").matches("(?i)true|false"))
            throw new Failure("请明确要打开还是关闭");
        if (("set_volume".equals(name) || "set_brightness".equals(name)) && args.optInt("percent", -1) < 0)
            throw new Failure("请提供有效的百分比");
        if ("screen_timeout".equals(name) && args.optInt("seconds", -1) < 1)
            throw new Failure("请提供有效的息屏秒数");
        if ("screen_power".equals(name) && !args.optString("action").matches("wake|sleep|toggle"))
            throw new Failure("请明确要亮屏还是息屏");
        if ("media_control".equals(name) && !args.optString("action").matches("play|pause|toggle|next|prev|previous|stop|status|open"))
            throw new Failure("请提供有效的媒体操作");
        if ("music_search_play".equals(name) && args.optString("query").trim().isEmpty())
            throw new Failure("请提供音乐名称");
        switch (name == null ? "" : name) {
            case "open_app": return TimedWork.run(15000L, () -> openApp(ctx, args.optString("name", "")));
            case "close_app": return closeApp(ctx, args.optString("name", ""));
            case "close_all_apps": return closeAllApps(ctx);
            case "list_running_apps": return listRunningApps(ctx);
            case "list_apps": return listApps(ctx);
            case "device_status": return deviceStatus(ctx);
            case "set_wifi": return setWifi(args.optBoolean("enabled", true));
            case "set_bluetooth": return TimedWork.run(4000L, () -> setBluetooth(args.optBoolean("enabled", true)));
            case "set_brightness": return setBrightness(ctx, args.optInt("percent", 50));
            case "set_volume": return setVolume(ctx, args.optInt("percent", 50), args.optString("stream", "media"));
            case "media_control": return TimedWork.run(45000L, () -> mediaControl(ctx, args.optString("action", "toggle")));
            case "music_search_play": return TimedWork.run(45000L, () -> NeteaseBridge.searchAndPlay(ctx, args.optString("query", "")));
            case "video_search_play": return TimedWork.run(35000L, () -> VideoBridge.searchAndPlay(ctx, args.optString("query", "")));
            case "set_reminder": return setReminder(ctx, args);
            case "list_reminders": return listReminders(ctx);
            case "cancel_reminder": return cancelReminder(ctx, args);
            case "web_search": return WebSearchTool.search(args.optString("query", ""), args.optInt("count", 5));
            case "web_fetch": return WebSearchTool.fetchUrl(args.optString("url", ""));
            case "open_url": return openUrl(ctx, args.optString("url", ""));
            case "screen_key": return screenKey(args.optString("key", ""));
            case "screen_power": return screenPower(args.optString("action", "toggle"));
            case "screen_timeout": return screenTimeout(args.optInt("seconds", 60));
            case "open_settings_page": return openSettingsPage(ctx, args.optString("page", "settings"));
            default:
                if (name != null && name.startsWith(McpClient.PREFIX)) return McpClient.execute(s, name, args);
                throw new Failure("未知工具: " + name);
        }
    }

    // ------------------------------------------------------------ reminders
    private static String setReminder(Context ctx, JSONObject args) {
        long now = System.currentTimeMillis();
        long triggerAt = 0L;
        if (args.has("trigger_at_ms")) {
            triggerAt = args.optLong("trigger_at_ms", 0L);
        } else if (args.has("time")) {
            Reminders.Parsed parsed = Reminders.parse(args.optString("time", "") + " 提醒我");
            if (parsed != null) triggerAt = parsed.triggerAt;
        } else if (args.has("hour")) {
            int h = args.optInt("hour", -1);
            int m = args.has("minute") ? args.optInt("minute", -1) : 0;
            if (h >= 0 && h <= 23 && m >= 0 && m <= 59) {
                Calendar cal = Calendar.getInstance();
                cal.set(Calendar.SECOND, 0);
                cal.set(Calendar.MILLISECOND, 0);
                cal.set(Calendar.HOUR_OF_DAY, h);
                cal.set(Calendar.MINUTE, m);
                if (cal.getTimeInMillis() <= now) cal.add(Calendar.DAY_OF_YEAR, 1);
                triggerAt = cal.getTimeInMillis();
            }
        } else {
            double seconds = args.optDouble("delay_seconds", args.optDouble("seconds", 0))
                    + args.optDouble("minutes", 0) * 60 + args.optDouble("hours", 0) * 3600;
            if (seconds >= 1 && seconds <= Reminders.MAX_AHEAD_MS / 1000L)
                triggerAt = now + Math.round(seconds * 1000);
        }
        if (triggerAt <= now || triggerAt - now > Reminders.MAX_AHEAD_MS)
            throw new Failure("请提供未来30天内的有效提醒时间，例如1分钟后或明天早上7点");
        String msg = args.optString("message", "").trim();
        if (msg.isEmpty()) msg = "到时间了";
        Reminders.Item it = Reminders.schedule(ctx, triggerAt, msg);
        if (it == null) throw new Failure("设置提醒失败，请稍后再试");
        return Reminders.spokenConfirmation(ctx, it);
    }

    private static String listReminders(Context ctx) {
        List<Reminders.Item> items = Reminders.load(ctx);
        if (items.isEmpty()) return "当前没有待触发的提醒";
        long now = System.currentTimeMillis();
        List<String> rows = new ArrayList<>();
        for (Reminders.Item it : items) {
            rows.add("ID " + it.id + "：" + Reminders.formatTime(it.triggerAt)
                    + "（" + (it.sending ? "交接待确认" : !it.automatic() ? "交接失败"
                    : Reminders.describeDelay(it.triggerAt, now)) + "）：" + it.message);
        }
        return "共有 " + items.size() + " 个提醒：\n" + join(rows, "\n");
    }

    private static String cancelReminder(Context ctx, JSONObject args) {
        if (args.optBoolean("all", false)) {
            int n = Reminders.cancelAll(ctx);
            if (n == 0) throw new Failure("当前没有可取消的提醒");
            return "已取消全部 " + n + " 个提醒";
        }
        long id = args.optLong("id", -1L);
        if (args.has("id") && id <= 0) throw new Failure("提醒 ID 无效，未取消提醒");
        if (id > 0L) {
            if (Reminders.cancelById(ctx, id) == 0) throw new Failure("没有找到 ID 为 " + id + " 的提醒");
            return "已取消提醒";
        }
        String q = args.optString("query", "").trim();
        if (!q.isEmpty()) {
            int n = Reminders.cancelMatching(ctx, q);
            if (n == 0) throw new Failure("没有找到包含「" + q + "」的提醒");
            return "已取消 " + n + " 个提醒";
        }
        List<Reminders.Item> items = Reminders.load(ctx);
        if (items.isEmpty()) throw new Failure("当前没有可取消的提醒");
        Reminders.Item first = items.get(0);
        if (args.length() > 0) throw new Failure("取消条件无效，未取消提醒");
        if (Reminders.cancelById(ctx, first.id) == 0) throw new Failure("当前没有可取消的提醒");
        return "已取消最近的一个提醒：" + Reminders.formatTime(first.triggerAt) + " " + first.message;
    }

    private static String trunc(String s, int max) {
        if (s == null) return "";
        String t = s.trim();
        return t.length() > max ? t.substring(0, max) + "\n…(已截断)" : t;
    }

    // ------------------------------------------------------------ local tools
    private static String openApp(Context ctx, String rawName) {
        String q = rawName == null ? "" : rawName.trim();
        q = q.replaceAll("^(打开|启动|运行|进入|跳到)+\\s*", "").trim();
        q = q.replaceAll("[。.!！\\s]+$", "").trim();
        if (q.isEmpty()) throw new Failure("请提供应用名称或包名");
        String low = q.toLowerCase(Locale.ROOT);
        String compact = low.replaceAll("\\s+", "");
        if (compact.equals("mt") || compact.equals("mt管理") || compact.equals("mt管理器")
                || compact.equals("mt管理器专业版") || compact.equals("mt管理器破解版")) {
            q = "MT管理器";
            low = "mt管理器";
            compact = "mt管理器";
        }
        if ("桌面".equals(q) || "主屏".equals(q) || "home".equals(low) || "launcher".equals(low) || "小米桌面".equals(q)) {
            String[] r = RootBridge.execSync("input keyevent KEYCODE_HOME", 2500);
            if (!"0".equals(r[0])) throw new Failure("回到桌面失败");
            return "已回到桌面";
        }
        if ("大爱设置".equals(q) || "大爱AI设置".equals(q) || "大爱ai设置".equals(low) || "小爱分流设置".equals(q)) {
            String[] r = RootBridge.execSync("am start -n com.lx04.ai.settings/.MainActivity", 4000);
            if (!RootBridge.launched(r)) throw new Failure("打开大爱设置失败，请检查应用是否可用");
            return "已打开大爱AI设置";
        }
        if ("设置".equals(q) || "系统设置".equals(q) || "settings".equals(low)) {
            String[] r = RootBridge.execSync("am start -a android.settings.SETTINGS", 4000);
            if (!RootBridge.launched(r)) throw new Failure("打开系统设置失败，请检查应用是否可用");
            return "已打开系统设置";
        }
        if ("音乐".equals(q) || "音乐播放器".equals(q) || "网易云".equals(q) || "网易云音乐".equals(q)
                || "网易云手表版".equals(q) || "网易云音乐手表版".equals(q) || "netease".equals(low)) {
            return NeteaseBridge.openApp(ctx);
        }
        PackageManager pm = ctx.getPackageManager();
        Intent main = new Intent(Intent.ACTION_MAIN);
        main.addCategory(Intent.CATEGORY_LAUNCHER);
        List<ResolveInfo> ris = pm.queryIntentActivities(main, 0);
        ResolveInfo best = null;
        int bestScore = 0;
        for (ResolveInfo ri : ris) {
            String pkg = ri.activityInfo.packageName;
            CharSequence labCs = ri.loadLabel(pm);
            String label = labCs == null ? "" : labCs.toString();
            String ll = label.toLowerCase(Locale.ROOT);
            String llCompact = ll.replaceAll("\\s+", "");
            int score = 0;
            if (pkg.equalsIgnoreCase(q)) score = 120;
            else if (label.equalsIgnoreCase(q)) score = 100;
            else if (llCompact.equals(compact)) score = 95;
            else if (ll.contains(low) && low.length() >= 1) score = 60 + Math.min(20, low.length());
            else if (llCompact.contains(compact) && compact.length() >= 1) score = 60 + Math.min(20, compact.length());
            else if (pkg.toLowerCase(Locale.ROOT).contains(low) && low.length() >= 2) score = 50;
            if (score > bestScore) { bestScore = score; best = ri; }
        }
        if (best == null) throw new Failure("没有找到匹配「" + rawName + "」的应用，可先调用 list_apps 查看可用应用");
        String pkg = best.activityInfo.packageName;
        String act = best.activityInfo.name;
        String label = String.valueOf(best.loadLabel(pm));
        String cmd = "am start -n " + shQuote(pkg + "/" + act);
        String[] r = RootBridge.execSync(cmd, 4500);
        if (RootBridge.launched(r)) return "已打开「" + label + "」";
        if (Thread.currentThread().isInterrupted()) throw new Failure("操作已取消");
        if ("124".equals(r[0])) throw new Failure("打开应用超时，未确认启动结果");
        // Fallback: direct startActivity from the foreground service.
        try {
            Intent launch = pm.getLaunchIntentForPackage(pkg);
            if (launch == null) {
                launch = new Intent(Intent.ACTION_MAIN);
                launch.addCategory(Intent.CATEGORY_LAUNCHER);
                launch.setClassName(pkg, act);
            }
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
            ctx.startActivity(launch);
            return "已打开「" + label + "」";
        } catch (Throwable t) {
            throw new Failure("打开「" + label + "」失败，请检查应用是否可用");
        }
    }

    private static boolean isProtectedPkg(String pkg) {
        return IdleGuard.isProtectedPkg(pkg);
    }

    private static String foregroundPackage() {
        String[] r = RootBridge.execSync("dumpsys window windows 2>/dev/null | grep -E 'mCurrentFocus|mFocusedApp' | head -2", 2500);
        if (r == null || r[1] == null) return "";
        Matcher m = Pattern.compile("([a-zA-Z][a-zA-Z0-9_]*\\.[a-zA-Z0-9_.]+)/").matcher(r[1]);
        while (m.find()) {
            String pkg = m.group(1);
            if (!"android".equals(pkg)) return pkg;
        }
        return "";
    }

    private static String appLabel(Context ctx, String pkg) {
        try {
            PackageManager pm = ctx.getPackageManager();
            return String.valueOf(pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)));
        } catch (Throwable ignored) { return pkg; }
    }

    /** Returns {pkg,label}; pkg null when unknown. */
    private static String[] resolveCloseTarget(Context ctx, String rawName) {
        String q = rawName == null ? "" : rawName.trim();
        q = q.replaceAll("^(把|将|帮我|请)*\\s*", "").trim();
        q = q.replaceAll("^(关闭|关掉|退出|结束|杀掉|杀死|强制停止|停掉|干掉)+\\s*", "").trim();
        q = q.replaceAll("(关掉|关闭|退出|结束|退了|干掉|吧|呗|啊)+$", "").trim();
        q = q.replaceAll("^[「『\"']+|[」』\"']+$", "").trim();
        String low = q.toLowerCase(Locale.ROOT);
        String compact = low.replaceAll("\\s+", "");
        if (compact.isEmpty() || compact.equals("当前") || compact.equals("前台") || compact.equals("这个")
                || compact.equals("它") || compact.equals("当前应用") || compact.equals("前台应用")
                || compact.equals("刚才") || compact.equals("这个应用")) {
            String fg = foregroundPackage();
            return new String[]{fg, fg.isEmpty() ? "" : appLabel(ctx, fg)};
        }
        if (compact.equals("桌面") || compact.equals("主屏") || compact.equals("小米桌面") || compact.equals("launcher")
                || compact.equals("小爱") || compact.equals("小爱同学") || compact.equals("小爱桌面")) {
            return new String[]{"com.xiaomi.micolauncher", "小爱桌面"};
        }
        if (compact.equals("大爱") || compact.equals("大爱ai") || compact.equals("大爱ai助手") || compact.equals("大爱服务")) {
            return new String[]{"com.lx04.ai", "大爱AI"};
        }
        if (compact.equals("大爱设置") || compact.equals("大爱ai设置") || compact.equals("小爱分流设置")) {
            return new String[]{"com.lx04.ai.settings", "大爱AI设置"};
        }
        if (compact.equals("设置") || compact.equals("系统设置") || compact.equals("settings")) {
            return new String[]{"com.android.settings", "设置"};
        }
        if (compact.equals("音乐") || compact.equals("网易云") || compact.equals("网易云音乐")
                || compact.equals("网易云手表版") || compact.equals("网易云音乐手表版") || compact.equals("netease")) {
            return new String[]{"com.netease.cloudmusic.iot", "网易云音乐"};
        }
        PackageManager pm = ctx.getPackageManager();
        Intent main = new Intent(Intent.ACTION_MAIN);
        main.addCategory(Intent.CATEGORY_LAUNCHER);
        List<ResolveInfo> ris;
        try { ris = pm.queryIntentActivities(main, 0); } catch (Throwable t) { ris = new ArrayList<>(); }
        ResolveInfo best = null;
        int bestScore = 0;
        for (ResolveInfo ri : ris) {
            String pkg = ri.activityInfo.packageName;
            if ("com.xiaomi.micolauncher".equals(pkg) && !(low.contains("桌面") || low.contains("小爱"))) continue;
            CharSequence labCs = ri.loadLabel(pm);
            String label = labCs == null ? "" : labCs.toString();
            String ll = label.toLowerCase(Locale.ROOT);
            String llCompact = ll.replaceAll("\\s+", "");
            int score = 0;
            if (pkg.equalsIgnoreCase(q)) score = 120;
            else if (label.equalsIgnoreCase(q)) score = 100;
            else if (llCompact.equals(compact)) score = 95;
            else if (!low.isEmpty() && ll.contains(low)) score = 60 + Math.min(20, low.length());
            else if (!compact.isEmpty() && llCompact.contains(compact)) score = 60 + Math.min(20, compact.length());
            else if (low.length() >= 2 && pkg.toLowerCase(Locale.ROOT).contains(low)) score = 50;
            if (score > bestScore) { bestScore = score; best = ri; }
        }
        if (best == null) return new String[]{null, q};
        String pkg = best.activityInfo.packageName;
        String label = best.loadLabel(pm) == null ? pkg : best.loadLabel(pm).toString();
        return new String[]{pkg, label};
    }

    private static String closeApp(Context ctx, String rawName) {
        String[] target = resolveCloseTarget(ctx, rawName);
        String pkg = target[0];
        String label = target[1];
        if (pkg == null || pkg.isEmpty()) {
            if (label != null && !label.isEmpty() && rawName != null && !rawName.trim().isEmpty()
                    && !rawName.replaceAll("^(关闭|关掉|退出|结束|杀掉|强制停止)\\s*", "").trim().isEmpty()) {
                throw new Failure("没有找到匹配「" + rawName.trim() + "」的应用，可先调用 list_apps 查看已安装应用");
            }
            throw new Failure("当前没有可关闭的应用");
        }
        if ("com.xiaomi.micolauncher".equals(pkg)) throw new Failure("小爱桌面是设备桌面，不能关闭");
        if ("com.lx04.ai".equals(pkg)) throw new Failure("大爱AI 核心服务正在后台负责语音，不能关闭");
        if (isProtectedPkg(pkg)) throw new Failure("「" + appLabel(ctx, pkg) + "」是系统核心应用，不能关闭");
        String fg = foregroundPackage();
        String[] r = RootBridge.execSync("am force-stop " + shQuote(pkg), 4000);
        if (!"0".equals(r[0])) throw new Failure("关闭「" + label + "」失败");
        // Force-stopping the foreground app returns to home automatically; never send extra keys to background apps.
        return "已关闭「" + (label == null || label.isEmpty() ? pkg : label) + "」" + (pkg.equals(fg) ? "，已回到桌面" : "");
    }

    private static String closeAllApps(Context ctx) {
        List<String> targets = IdleGuard.cleanupPackages(ctx);
        String[] r = RootBridge.execSync(IdleGuard.cleanupCommand(false, "", targets), 9000);
        if (!"0".equals(r[0])) throw new Failure("读取应用列表失败");
        List<String> closedPkgs = IdleGuard.closedPackages(r[1]);
        if (closedPkgs.isEmpty()) return "后台没有正在运行的应用";
        List<String> closed = new ArrayList<>();
        for (String pkg : closedPkgs) closed.add(appLabel(ctx, pkg));
        return "已清理后台应用：" + join(closed, "、");
    }

    private static String listRunningApps(Context ctx) {
        String fg = foregroundPackage();
        List<String> pkgs = new ArrayList<>();
        pkgs.add("com.xiaomi.micolauncher");
        pkgs.add("com.lx04.ai");
        pkgs.add("com.lx04.ai.settings");
        pkgs.add("com.netease.cloudmusic.iot");
        String[] r = RootBridge.execSync("pm list packages -3 2>/dev/null", 3000);
        if (r[1] != null) {
            for (String line : r[1].split("\\r?\\n")) {
                String pkg = line.trim();
                if (pkg.startsWith("package:")) pkg = pkg.substring(8).trim();
                if (!pkg.isEmpty() && !pkgs.contains(pkg)) pkgs.add(pkg);
            }
        }
        List<String> rows = new ArrayList<>();
        for (String pkg : pkgs) {
            String[] pid = RootBridge.execSync("pidof " + shQuote(pkg), 1200);
            String p = pid[1] == null ? "" : pid[1].trim();
            if (p.isEmpty() && !pkg.equals(fg)) continue;
            rows.add(appLabel(ctx, pkg) + (pkg.equals(fg) ? "（前台）" : ""));
        }
        return rows.isEmpty() ? "当前没有已启动的应用" : "正在运行：" + join(rows, "、");
    }

    private static String shQuote(String s) {
        if (s == null) return "''";
        return "'" + s.replace("'", "'\\''") + "'";
    }

    private static String listApps(Context ctx) {
        PackageManager pm = ctx.getPackageManager();
        Intent main = new Intent(Intent.ACTION_MAIN);
        main.addCategory(Intent.CATEGORY_LAUNCHER);
        List<ResolveInfo> ris = pm.queryIntentActivities(main, 0);
        List<String> rows = new ArrayList<>();
        rows.add("网易云音乐 (com.netease.cloudmusic.iot，可用 open_app 或音乐工具)");
        rows.add("大爱AI设置 (com.lx04.ai.settings)");
        for (ResolveInfo ri : ris) {
            String pkg = ri.activityInfo.packageName;
            if ("com.lx04.ai.settings".equals(pkg) || "com.netease.cloudmusic.iot".equals(pkg)) continue;
            CharSequence l = ri.loadLabel(pm);
            String label = l == null ? pkg : l.toString();
            rows.add(label + " (" + pkg + ")");
            if (rows.size() >= 65) break;
        }
        Collections.sort(rows, new Comparator<String>() {
            @Override public int compare(String a, String b) { return a.compareToIgnoreCase(b); }
        });
        return "可打开的应用（" + rows.size() + "）：\n- " + join(rows, "\n- ");
    }

    private static String join(List<String> list, String sep) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < list.size(); i++) {
            if (i > 0) sb.append(sep);
            sb.append(list.get(i));
        }
        return sb.toString();
    }

    private static String deviceStatus(Context ctx) {
        StringBuilder sb = new StringBuilder();
        try {
            Intent batt = ctx.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (batt != null) {
                int level = batt.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
                int scale = batt.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
                int pct = scale > 0 ? Math.round(level * 100f / scale) : level;
                int temp = batt.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0);
                int status = batt.getIntExtra(BatteryManager.EXTRA_STATUS, 0);
                boolean charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL;
                sb.append("电量：").append(pct).append("%").append(charging ? "（充电中）" : "")
                  .append("，温度 ").append(String.format(Locale.ROOT, "%.1f℃", temp / 10f)).append("\n");
            }
        } catch (Throwable ignored) {}
        try {
            long up = SystemClock.elapsedRealtime() / 1000L;
            sb.append("运行时长：").append(up / 3600).append(" 小时 ").append((up % 3600) / 60).append(" 分钟\n");
        } catch (Throwable ignored) {}
        try {
            PowerManager pm = (PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
            sb.append("屏幕：").append(pm != null && pm.isInteractive() ? "亮屏" : "息屏").append("\n");
        } catch (Throwable ignored) {}
        try {
            WifiManager wm = (WifiManager) ctx.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            sb.append("Wi-Fi：").append(wm != null && wm.isWifiEnabled() ? "已开启" : "已关闭");
            sb.append("\n");
        } catch (Throwable ignored) {}
        try {
            BluetoothAdapter ba = BluetoothAdapter.getDefaultAdapter();
            sb.append("蓝牙：").append(ba != null && ba.isEnabled() ? "已开启" : "已关闭").append("\n");
        } catch (Throwable ignored) {}
        try {
            int br = android.provider.Settings.System.getInt(ctx.getContentResolver(), android.provider.Settings.System.SCREEN_BRIGHTNESS, -1);
            sb.append("亮度：").append(br).append("/255（约 ").append(Math.round(br * 100f / 255f)).append("%）\n");
        } catch (Throwable ignored) {}
        try {
            int to = android.provider.Settings.System.getInt(ctx.getContentResolver(), android.provider.Settings.System.SCREEN_OFF_TIMEOUT, -1);
            if (to > 0) sb.append("自动息屏：").append(to / 1000).append(" 秒\n");
        } catch (Throwable ignored) {}
        try {
            AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
            if (am != null) {
                int cur = am.getStreamVolume(AudioManager.STREAM_MUSIC);
                int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
                sb.append("媒体音量：").append(max > 0 ? Math.round(cur * 100f / max) : cur).append("%\n");
            }
        } catch (Throwable ignored) {}
        return sb.toString().trim();
    }

    private static String setWifi(boolean enable) {
        String[] r = RootBridge.execSync("svc wifi " + (enable ? "enable" : "disable"), 4000);
        if (!"0".equals(r[0])) throw new Failure("切换 Wi-Fi 失败");
        return enable ? "Wi-Fi 已打开" : "Wi-Fi 已关闭";
    }

    private static String setBluetooth(boolean enable) {
        String err = BluetoothBridge.setEnabled(enable);
        if (err != null) throw new Failure("切换蓝牙失败：" + err);
        return enable ? "蓝牙已打开" : "蓝牙已关闭";
    }

    private static String setBrightness(Context ctx, int percent) {
        int p = Math.max(0, Math.min(100, percent));
        int val = Math.round(p * 255f / 100f);
        try { android.provider.Settings.System.putInt(ctx.getContentResolver(), android.provider.Settings.System.SCREEN_BRIGHTNESS_MODE, 0); } catch (Throwable ignored) {}
        String[] r = RootBridge.execSync("settings put system screen_brightness_mode 0; settings put system screen_brightness " + val, 2500);
        if (!"0".equals(r[0])) throw new Failure("设置亮度失败");
        return "亮度已设为 " + p + "%";
    }

    private static String setVolume(Context ctx, int percent, String streamRaw) {
        int p = Math.max(0, Math.min(100, percent));
        String s = streamRaw == null ? "media" : streamRaw.trim().toLowerCase(Locale.ROOT);
        int stream;
        String label;
        switch (s) {
            case "ring": case "ringtone": stream = AudioManager.STREAM_RING; label = "铃声音量"; break;
            case "alarm": stream = AudioManager.STREAM_ALARM; label = "闹钟音量"; break;
            case "call": stream = AudioManager.STREAM_VOICE_CALL; label = "通话音量"; break;
            case "notification": stream = AudioManager.STREAM_NOTIFICATION; label = "通知音量"; break;
            default: stream = AudioManager.STREAM_MUSIC; label = "媒体音量"; break;
        }
        AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
        if (am == null) throw new Failure("音频服务不可用");
        int cap = SafeAudio.capPercentFor(stream);
        boolean capped = p > cap;
        if (capped) p = cap;
        int max = am.getStreamMaxVolume(stream);
        if (max <= 0) throw new Failure("无法确认音量上限");
        int target = Math.min(SafeAudio.ceiling(stream, max), Math.round(p * max / 100f));
        am.setStreamVolume(stream, target, 0);
        int actual = am.getStreamVolume(stream);
        if (actual != target) {
            SafeAudio.capStream(ctx, stream);
            throw new Failure("未能确认目标音量");
        }
        p = Math.round(actual * 100f / max);
        return label + "已设为 " + p + "%" + (capped ? "（已启用防重启安全上限）" : "");
    }

    private static String mediaControl(Context ctx, String action) {
        String a = action == null ? "" : action.trim().toLowerCase(Locale.ROOT);
        if (NeteaseBridge.isInstalled(ctx)) return NeteaseBridge.control(ctx, a);
        if (!"play".equals(a) && !"pause".equals(a) && !"toggle".equals(a) && !"next".equals(a) && !"prev".equals(a)) {
            throw new Failure("设备未安装网易云音乐手表版");
        }
        if (!"pause".equals(a)) SafeAudio.capStream(ctx, AudioManager.STREAM_MUSIC);
        int code;
        switch (a) {
            case "play": code = android.view.KeyEvent.KEYCODE_MEDIA_PLAY; break;
            case "pause": code = android.view.KeyEvent.KEYCODE_MEDIA_PAUSE; break;
            case "next": code = android.view.KeyEvent.KEYCODE_MEDIA_NEXT; break;
            case "prev": code = android.view.KeyEvent.KEYCODE_MEDIA_PREVIOUS; break;
            default: code = android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE; break;
        }
        AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
        if (am == null) throw new Failure("音频服务不可用");
        long now = SystemClock.uptimeMillis();
        am.dispatchMediaKeyEvent(new android.view.KeyEvent(now, now, android.view.KeyEvent.ACTION_DOWN, code, 0));
        am.dispatchMediaKeyEvent(new android.view.KeyEvent(now, now + 6, android.view.KeyEvent.ACTION_UP, code, 0));
        return "已发送媒体控制: " + a;
    }

    private static String openUrl(Context ctx, String raw) {
        String url = raw == null ? "" : raw.trim();
        if (!url.startsWith("http://") && !url.startsWith("https://")) throw new Failure("只支持 http/https 网址");
        try {
            Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(i);
            return "已打开网址 " + url;
        } catch (Throwable t) {
            String[] r = RootBridge.execSync("am start -a android.intent.action.VIEW -d " + shQuote(url), 4000);
            if (!RootBridge.launched(r)) throw new Failure("打开网址失败，请检查应用是否可用");
            return "已打开网址 " + url;
        }
    }

    private static String screenKey(String key) {
        String k = key == null ? "" : key.trim().toLowerCase(Locale.ROOT);
        int code;
        switch (k) {
            case "home": code = 3; break;
            case "back": code = 4; break;
            case "power": code = 26; break;
            case "menu": code = 82; break;
            case "enter": code = 66; break;
            case "up": code = 19; break;
            case "down": code = 20; break;
            case "left": code = 21; break;
            case "right": code = 22; break;
            case "del": case "delete": code = 67; break;
            case "search": code = 84; break;
            case "app_switch": code = 187; break;
            default: throw new Failure("不支持的按键: " + key);
        }
        String[] r = RootBridge.execSync("input keyevent " + code, 2500);
        if (!"0".equals(r[0])) throw new Failure("发送按键失败");
        return "已发送按键 " + k;
    }

    private static String screenPower(String action) {
        String a = action == null ? "" : action.trim().toLowerCase(Locale.ROOT);
        String cmd;
        String label;
        if ("wake".equals(a)) { cmd = "input keyevent 224"; label = "屏幕已点亮"; }
        else if ("sleep".equals(a)) { cmd = "input keyevent 223"; label = "屏幕已熄灭"; }
        else { cmd = "input keyevent 26"; label = "已切换屏幕电源状态"; }
        String[] r = RootBridge.execSync(cmd, 2500);
        if (!"0".equals(r[0])) throw new Failure("屏幕控制失败");
        return label;
    }

    private static String screenTimeout(int seconds) {
        int s = Math.max(5, Math.min(1800, seconds));
        String[] r = RootBridge.execSync("settings put system screen_off_timeout " + (s * 1000), 2500);
        if (!"0".equals(r[0])) throw new Failure("设置自动息屏失败");
        return "自动息屏已设为 " + s + " 秒";
    }

    private static String openSettingsPage(Context ctx, String page) {
        String p = page == null ? "" : page.trim().toLowerCase(Locale.ROOT);
        if ("daai".equals(p) || "大爱".equals(p)) {
            String[] r = RootBridge.execSync("am start -n com.lx04.ai.settings/.MainActivity", 4000);
            if (!RootBridge.launched(r)) throw new Failure("打开大爱设置失败，请检查设置包是否已安装");
            return "已打开大爱AI设置";
        }
        String action;
        switch (p) {
            case "wifi": action = "android.settings.WIFI_SETTINGS"; break;
            case "bluetooth": action = "android.settings.BLUETOOTH_SETTINGS"; break;
            case "sound": action = "android.settings.SOUND_SETTINGS"; break;
            case "display": action = "android.settings.DISPLAY_SETTINGS"; break;
            case "apps": case "app": action = "android.settings.APPLICATION_SETTINGS"; break;
            case "storage": action = "android.settings.INTERNAL_STORAGE_SETTINGS"; break;
            case "battery": action = "android.settings.BATTERY_SAVING_SETTINGS"; break;
            case "location": action = "android.settings.LOCATION_SOURCE_SETTINGS"; break;
            case "date": action = "android.settings.DATE_SETTINGS"; break;
            case "accessibility": action = "android.settings.ACCESSIBILITY_SETTINGS"; break;
            case "home": action = "android.settings.HOME_SETTINGS"; break;
            case "device_info": action = "android.settings.DEVICE_INFO_SETTINGS"; break;
            case "settings": action = "android.settings.SETTINGS"; break;
            default: throw new Failure("不支持的设置页面");
        }
        String[] r = RootBridge.execSync("am start -a " + action, 4000);
        if (!RootBridge.launched(r)) throw new Failure("打开设置页失败，请检查应用是否可用");
        return "已打开系统设置页：" + p;
    }
}
