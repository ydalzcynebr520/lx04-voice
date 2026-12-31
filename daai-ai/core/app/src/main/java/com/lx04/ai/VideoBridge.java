package com.lx04.ai;

import android.content.Context;
import android.net.Uri;
import android.os.SystemClock;

import org.json.JSONObject;

import java.util.Locale;

/**
 * 大爱 AI 爱奇艺（com.qiyi.video.speaker）视频搜索播放桥接：
 * - 语义分流：动画片/电影/电视剧/动漫/少儿内容以及「小猪佩奇」等动画片名走视频，不走网易云；
 * - 拉起：iqiyi://com.qiyi.video.speaker/app?command=search_key&param=...（param 需双重 urlencode 的 {"searchKey":...}）；
 * - 自动点首条搜索结果，进入播放器。800×480 固定布局，坐标实机校准。
 */
public final class VideoBridge {
    private static final String TAG = "DaAiAI";
    public static final String PKG = "com.qiyi.video.speaker";
    private static final String SEARCH_ACT = ".activity.SearchActivity";
    private static final int TAP_X = 320;
    private static final int TAP_Y = 132;

    private static final String[] KNOWN_VIDEO_TITLES = new String[]{
            "小猪佩奇", "小猪佩琪", "小猪佩琦", "汪汪队", "超级飞侠", "超级小熊布迷", "熊出没",
            "奥特曼", "猪猪侠", "喜羊羊", "美羊羊", "灰太狼", "哆啦a梦", "哆啦A梦", "多啦a梦",
            "蜡笔小新", "名侦探柯南", "柯南", "奶龙", "布鲁伊", "海底小纵队", "宝宝巴士", "贝乐虎",
            "巴塔木", "萌鸡小队", "咖宝车神", "变形金刚", "斗罗大陆", "刺客伍六七", "三体",
            "庆余年", "甄嬛传", "西游记", "哪吒", "大头儿子", "小头爸爸", "天线宝宝", "花园宝宝",
            "米奇妙妙屋", "猫和老鼠", "海绵宝宝", "樱桃小丸子", "数码宝贝", "宝可梦", "火影忍者",
            "海贼王", "龙珠", "巴啦啦小魔仙", "铠甲勇士", "巨神战击队", "小马宝莉", "爱探险的朵拉",
            "朵拉", "倒霉熊", "爆笑虫子", "可可小爱", "图图", "大耳朵图图", "小猪佩奇", "佩奇"
    };

    private VideoBridge() {}

    public static boolean isInstalled(Context c) {
        if (c == null) return false;
        try {
            c.getPackageManager().getPackageInfo(PKG, 0);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private static String shq(String s) {
        if (s == null) return "''";
        return "'" + s.replace("'", "'\\''") + "'";
    }

    private static boolean hasVideoWord(String s) {
        if (s == null) return false;
        String l = s.toLowerCase(Locale.ROOT);
        return l.matches(".*(视频|动画片|动画|动漫|电影|电视剧|电视|剧集|综艺|纪录片|少儿|儿童|爱奇艺|iqiyi|奇艺|哔哩哔哩|b站|bilibili|追剧|追番).*");
    }

    private static boolean hasMusicWord(String s) {
        if (s == null) return false;
        String l = s.toLowerCase(Locale.ROOT);
        return l.matches(".*(歌曲|音乐|专辑|歌手|原声|ost|伴奏|电台|广播|相声|有声书|故事|戏曲|评书|歌$|一首歌|首歌|听歌|唱歌|儿歌).*");
    }

    private static boolean isKnownVideoTitle(String s) {
        if (s == null) return false;
        String l = s.toLowerCase(Locale.ROOT);
        for (String t : KNOWN_VIDEO_TITLES) {
            if (l.contains(t.toLowerCase(Locale.ROOT))) return true;
        }
        return false;
    }

    /**
     * 判定一句话是否是「看/播放视频内容」，是则返回搜索关键词，否则返回 null（交给音乐/应用/AI）。
     * 例：播放小猪佩奇 -> 小猪佩奇；我想看汪汪队 -> 汪汪队；播放周杰伦的晴天 -> null。
     */
    public static String videoQueryFrom(String q) {
        if (q == null) return null;
        String s = q.trim();
        if (s.isEmpty()) return null;
        String low = s.toLowerCase(Locale.ROOT);

        // 「打开XX」优先走应用打开逻辑，不在这里抢爱奇艺/哔哩哔哩 App 启动。
        if (s.matches("^(打开|启动|运行|进入|跳到).*")) return null;

        boolean explicitVideo = hasVideoWord(s);
        boolean watchVerb = s.matches("^(我想看|我要看|想看|看|看一下|看看|观看|追剧|追番|看下).*");
        boolean listenVerb = s.matches("^(听一下|听|我想听|想听|来一首|来首|点一首|点首|点歌|听歌).*");
        boolean playVerb = s.matches("^(播放一下|播放|放一下|放|来一集|来集|来一首|来首|来点|来|搜索播放|搜索并播放|搜索|找一下|找).*");
        boolean musicWord = hasMusicWord(s);
        boolean knownVideo = isKnownVideoTitle(s);
        boolean lookWord = s.contains("看") || low.contains("追剧") || low.contains("追番");

        if (musicWord && !explicitVideo && !lookWord) return null;

        if (!watchVerb && !playVerb) return null;
        if (watchVerb && !explicitVideo && !knownVideo && (s.startsWith("看看")
                || WebSearchTool.shouldForceSearch(s) || s.matches(".*(时间|几点|电量|状态|应用|电脑).*"))) return null;
        boolean videoIntent = explicitVideo
                || (watchVerb && !listenVerb)
                || (playVerb && knownVideo && !listenVerb)
                || (playVerb && low.matches(".*(片|剧|动漫|动画|电影|电视|综艺|少儿|儿童).*"));
        if (!videoIntent) return null;

        // 仅「播放视频/动画片」而没有具体片名：不回落到音乐搜索，交给 AI 处理。
        String t = s;
        t = t.replaceAll("^(搜索并播放|搜索播放|播放一下|播放|放一下|放|我想看|我要看|想看|看一下|看看|看|观看|追剧|追番|来一集|来集|来一首|来首|来点|来|搜索|找一下|找|听一下|听)\\s*", "");
        t = t.replaceAll("^(爱奇艺|iqiyi|奇艺|哔哩哔哩|b站|bilibili)\\s*(上面的?|里的?|里面的?)?\\s*", "");
        t = t.replaceAll("^(动画片|动画|动漫|电影|电视剧|电视|剧集|综艺|纪录片|少儿|儿童|视频)\\s*", "");
        t = t.replaceAll("\\s*(动画片|动画|动漫|电影|电视剧|电视|剧集|综艺|纪录片|少儿|儿童|视频|吧|呗|啊|呀|嘛|哈)$", "");
        t = t.replaceAll("^[，,。.、:：\\s]+", "").trim();
        t = t.replaceAll("[。.!！?？\\s]+$", "").trim();
        if (t.isEmpty()) return null;
        if (t.matches("^(视频|视频播放器|本地视频|音乐|歌|歌曲|新闻|新闻联播|广播|电台|电影|电视剧|电视|综艺|动画|动画片|动漫|故事|有声书|相声|少儿|儿童|爱奇艺|奇艺|哔哩哔哩|b站)$")) {
            return null;
        }
        if (t.length() > 30) t = t.substring(0, 30);
        return t;
    }

    /** 音乐路径用：显式视频词（视频/动画片/电影/电视剧/综艺等）不应掉进网易云搜索。 */
    public static boolean isVideoPhrase(String s) {
        return hasVideoWord(s);
    }

    private static String cleanQuery(String raw) {
        if (raw == null) return "";
        String q = raw.trim();
        q = q.replaceAll("^(小爱同学|小爱|大爱|请|帮我|麻烦|给我|再|我要)+", "").trim();
        q = q.replaceAll("^(搜索并播放|搜索播放|播放一下|播放|放一下|放|我想看|我要看|想看|看一下|看看|看|观看|搜索|找一下|找|来一集|来集)\\s*", "").trim();
        q = q.replaceAll("^(爱奇艺|iqiyi|奇艺)\\s*(上面的?|里的?)?\\s*", "").trim();
        q = q.replaceAll("^(动画片|动画|动漫|电影|电视剧|电视|剧集|综艺|纪录片|少儿|儿童|视频)\\s*", "").trim();
        q = q.replaceAll("\\s*(动画片|动画|动漫|电影|电视剧|电视|剧集|综艺|纪录片|少儿|儿童|视频|吧|呗|啊|呀|嘛|哈|好吗|好不好)$", "").trim();
        q = q.replaceAll("^[，,。.、:：\\s]+", "").trim();
        q = q.replaceAll("[。.!！?？\\s]+$", "").trim();
        if (q.length() > 30) q = q.substring(0, 30);
        return q;
    }

    private static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new java.util.concurrent.CancellationException();
        }
    }

    private static String windowFocus() {
        String[] r = RootBridge.execSync("dumpsys window windows 2>/dev/null | grep -m1 mCurrentFocus", 5000);
        return "0".equals(r[0]) ? r[1] : "";
    }

    /**
     * 在爱奇艺搜索并播放视频。阻塞数秒（调用方在 AI worker 线程）；返回可直接播报的结果。
     */
    public static String searchAndPlay(Context c, String rawQuery) {
        String q = cleanQuery(rawQuery);
        if (q.isEmpty()) throw new AiTools.Failure("请告诉我想看的动画片或视频名字");
        if (!isInstalled(c)) throw new AiTools.Failure("设备上没有找到爱奇艺");
        SafeAudio.enforceAll(c);
        BridgeService.suppressThinkingOverlay(45000L);

        String param;
        try {
            JSONObject key = new JSONObject();
            key.put("searchKey", q);
            param = Uri.encode(Uri.encode(key.toString()));
        } catch (Throwable t) {
            throw new AiTools.Failure("搜索关键词处理失败");
        }
        String uri = "iqiyi://com.qiyi.video.speaker/app?command=search_key&param=" + param;
        // 如果爱奇艺在后台停留，先回到首页/搜索；用 VIEW intent 直接交给 SDK 处理。
        String cmd = "am start -a android.intent.action.VIEW -d " + shq(uri);
        String[] launch = RootBridge.execSync(cmd, 8000);
        DiagLog.i(TAG, "VideoBridge launch rc=" + launch[0]);

        if (!RootBridge.launched(launch)) throw new AiTools.Failure("爱奇艺搜索启动失败，请检查应用是否可用");
        long deadline = SystemClock.elapsedRealtime() + 10000L;
        boolean searchFocused = false;
        while (SystemClock.elapsedRealtime() < deadline) {
            sleep(300);
            String focus = windowFocus();
            if (focus.contains(PKG + "/") && focus.contains("SearchActivity")) {
                searchFocused = true;
                break;
            }
        }
        if (!searchFocused) throw new AiTools.Failure("等待爱奇艺搜索页超时，没有自动播放");

        // Keep the measured render delays and coordinates, but never tap a different
        // activity if the user switched apps or the player appeared between probes.
        int[] before = {2600, 1400, 1200};
        int[] after = {1800, 2000, 2200};
        for (int i = 0; i < before.length; i++) {
            sleep(before[i]);
            boolean tapped = RootBridge.tapIfFocused(PKG, "SearchActivity",
                    i == 2 ? 400 : TAP_X, i == 2 ? 150 : TAP_Y);
            if (tapped) sleep(after[i]);
            String focus = windowFocus();
            if (focus.contains(PKG + "/") && focus.contains("PlayerActivity"))
                return "已在爱奇艺打开《" + q + "》的播放页";
            if (!tapped || !focus.contains(PKG + "/") || !focus.contains("SearchActivity"))
                throw new AiTools.Failure("爱奇艺搜索页已离开或无法操作，未确认播放");
        }
        throw new AiTools.Failure("已在爱奇艺搜索《" + q + "》，但没有自动进入播放，请看一下屏幕");
    }

}
