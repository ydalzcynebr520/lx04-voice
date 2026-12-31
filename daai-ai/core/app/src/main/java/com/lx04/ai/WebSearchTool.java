package com.lx04.ai;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;

/**
 * 大爱联网搜索（v1.3.0）：
 *  - 天气：wttr.in 实时/预报（设备 IP 定位，支持“北京天气”“明天天气”）；
 *  - 新闻/热点：中新网即时新闻、新浪滚动新闻、Hacker News 时效检索；
 *  - 通用搜索：Bing RSS 按语言选择 zh-CN / en-US 市场，gzip 解压 + 非 2xx 识别 + 过滤首页结果；
 *  - 回退：DuckDuckGo HTML / Instant Answer。
 */
public final class WebSearchTool {
    private static final String UA = "Mozilla/5.0 (Linux; Android 8.1; LX04) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/96.0 Mobile Safari/537.36";

    private WebSearchTool() {}

    private static class Item {
        String title, link, snippet;
    }

    // ------------------------------------------------------------------ public entry
    public static String search(String query, int count) {
        if (query == null || query.trim().isEmpty()) return "搜索关键词为空";
        try {
            return TimedWork.run(16000L, () -> searchSources(query, count));
        } catch (Exception e) {
            return "联网搜索失败，请稍后再试";
        }
    }

    private static String searchSources(String query, int count) {
        String q = query.trim();
        int n = Math.max(1, Math.min(10, count <= 0 ? 5 : count));
        DiagLog.i("LX04Search", "web_search");
        try {
            if (isWeatherQuery(q)) {
                String w = weatherReply(q, n);
                if (w != null && !w.startsWith("天气查询失败")) return w;
                if (w != null) DiagLog.w("LX04Search", "weather unavailable");
            }
            if (isNewsQuery(q)) {
                List<Item> news = newsItems(q, n);
                if (!news.isEmpty()) return formatResults(q, news, n);
            }
            List<Item> items = new ArrayList<>();
            // 1) Bing RSS（按查询语言选择市场）
            try {
                items = bingRss(q, n, containsCjk(q) ? "zh" : "en");
            } catch (Throwable t) {
                DiagLog.w("LX04Search", "bing rss failed: " + t.getClass().getSimpleName());
            }
            if (items.isEmpty()) {
                try {
                    String html = httpGet("https://html.duckduckgo.com/html/?q=" + enc(q), 4500, containsCjk(q) ? "zh" : "en");
                    items = parseDdgHtml(html);
                } catch (Throwable t) {
                    DiagLog.w("LX04Search", "ddg html failed: " + t.getClass().getSimpleName());
                }
            }
            if (items.isEmpty()) {
                try {
                    String j = httpGet("https://api.duckduckgo.com/?format=json&no_html=1&skip_disambig=1&q=" + enc(q), 5000, "en");
                    String abs = extractJsonString(j, "AbstractText");
                    String absUrl = extractJsonString(j, "AbstractURL");
                    if (abs != null && !abs.isEmpty()) {
                        Item it = new Item();
                        it.title = extractJsonString(j, "Heading");
                        if (it.title == null || it.title.isEmpty()) it.title = q;
                        it.snippet = abs;
                        it.link = absUrl == null ? "" : absUrl;
                        items.add(it);
                    }
                    Matcher rm = Pattern.compile("\"Text\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"").matcher(j);
                    int added = 0;
                    while (rm.find() && items.size() < n) {
                        String txt = unescapeJson(rm.group(1));
                        if (txt == null || txt.trim().isEmpty()) continue;
                        Item it = new Item();
                        it.title = "相关结果 " + (++added);
                        it.snippet = txt;
                        it.link = "";
                        items.add(it);
                    }
                } catch (Throwable t) {
                    DiagLog.w("LX04Search", "ddg instant failed: " + t.getClass().getSimpleName());
                }
            }
            if (items.isEmpty()) return "没有搜索到与「" + q + "」相关的结果（网络受限或没有匹配）。";
            return formatResults(q, items, n);
        } catch (Throwable t) {
            return "联网搜索失败，请稍后再试";
        }
    }

    public static boolean isUsableResult(String r) {
        if (r == null) return false;
        String t = r.trim();
        if (t.isEmpty()) return false;
        if (t.startsWith("没有搜索到") || t.startsWith("联网搜索失败")
                || t.startsWith("搜索关键词为空") || t.startsWith("天气查询失败")) return false;
        return t.startsWith("实时天气") || t.startsWith("天气预报") || t.contains("\n1. ");
    }

    /** 明确的实时检索意图：模型若漏调 web_search，由 AiClientLite 强制补搜。 */
    public static boolean shouldForceSearch(String text) {
        if (text == null) return false;
        String t = text.trim();
        if (t.isEmpty() || t.length() > 100) return false;
        if (t.startsWith("播放") || t.startsWith("放") || t.startsWith("听") || t.startsWith("来一首")) return false;
        if (t.contains("怎么形成") || t.contains("为什么") || t.contains("是什么") || t.contains("原理")
                || t.contains("区别") || t.contains("教程") || t.contains("如何")) return false;
        if (t.matches("^(搜索|搜一下|搜一搜|查一下|查查|查询|帮我查|帮我搜|帮我搜索|百度一下|上网查|联网搜索).*")) return true;
        if (isWeatherQuery(t) || isNewsQuery(t)) return true;
        return t.matches(".*(最新消息|最新进展|最新动态|最近新闻|最新款|最近上映|汇率|股价|金价|油价|比分|赛程|热搜|今天发生了什么|今日热点).*")
                || t.toLowerCase(Locale.ROOT).matches(".*(latest news|breaking news|news today|current weather|weather today|latest updates|headlines).*");
    }

    public static String extractSearchQuery(String text) {
        String s = text == null ? "" : text.trim();
        for (int i = 0; i < 3; i++) {
            String n = s.replaceFirst("^(小爱同学|小爱|大爱|请问|请|帮我|麻烦|联网搜索|搜索一下|搜索|搜一下|搜一搜|查一下|查查|查询|百度一下|上网查|给我查|看看)+", "").trim();
            if (n.equals(s)) break;
            s = n;
        }
        s = s.replaceAll("^(一下|一下下|下)+", "").trim();
        s = s.replaceAll("[。.!！?？\\s]+$", "").trim();
        return s.length() > 80 ? s.substring(0, 80) : s;
    }

    public static String fetchUrl(String url) {
        if (url == null || !url.matches("(?i)^https?://.+")) throw new AiTools.Failure("网址无效（仅支持 http/https）");
        try {
            return TimedWork.run(12000L, () -> fetchPage(url));
        } catch (Exception e) {
            throw new AiTools.Failure("网页抓取失败，请稍后再试");
        }
    }

    private static String fetchPage(String url) {
        try {
            String body = httpGet(url.trim(), 9000, containsCjk(url) ? "zh" : "en");
            String title = "";
            Matcher tm = Pattern.compile("(?is)<title[^>]*>(.*?)</title>").matcher(body);
            if (tm.find()) title = stripTags(tm.group(1));
            String text = body.replaceAll("(?is)<script[^>]*>.*?</script>", " ")
                    .replaceAll("(?is)<style[^>]*>.*?</style>", " ")
                    .replaceAll("(?is)<!--.*?-->", " ");
            text = stripTags(text).replaceAll("\\s+", " ").trim();
            if (text.length() > 4200) text = text.substring(0, 4200) + "…";
            StringBuilder sb = new StringBuilder();
            if (!title.isEmpty()) sb.append("标题：").append(title).append("\n");
            sb.append(text);
            return sb.toString();
        } catch (Throwable t) {
            throw new AiTools.Failure("网页抓取失败，请稍后再试");
        }
    }

    // ------------------------------------------------------------------ weather
    private static boolean isWeatherQuery(String q) {
        if (q == null) return false;
        if (q.contains("怎么形成") || q.contains("为什么") || q.contains("是什么") || q.contains("原理") || q.contains("区别")) return false;
        if (q.matches("^播放.*") || q.matches("^放.*") || q.matches("^听.*")) return false;
        return q.contains("天气") || q.contains("气温") || q.contains("温度") || q.contains("下雨")
                || q.contains("下雪") || q.contains("冷不冷") || q.contains("热不热") || q.contains("空气质量") || q.contains("雾霾");
    }

    private static String weatherReply(String q, int n) {
        String city = extractCity(q);
        String area = city;
        String wttrTarget;
        if (city.isEmpty()) {
            String[] loc = ipLocation(); // {areaName, lat, lon}
            if (loc != null) {
                area = loc[0];
                wttrTarget = loc[1] + "," + loc[2];
            } else {
                wttrTarget = "";
            }
        } else {
            wttrTarget = city;
        }
        String url = "https://wttr.in/" + (wttrTarget.isEmpty() ? "" : enc(wttrTarget)) + "?format=j1&lang=zh";
        try {
            String json = httpGet(url, 7000, "zh");
            JSONObject o = new JSONObject(json);
            JSONObject cur = firstObj(o.optJSONArray("current_condition"));
            JSONArray days = o.optJSONArray("weather");
            int dayIdx = q.contains("后天") ? 2 : q.contains("明天") ? 1 : 0;
            JSONObject wd = days == null ? null : days.optJSONObject(dayIdx);
            if (area.isEmpty()) {
                JSONObject na = firstObj(o.optJSONArray("nearest_area"));
                if (na != null) {
                    area = firstValue(na.optJSONArray("areaName"));
                    if (area.isEmpty()) area = firstValue(na.optJSONArray("region"));
                }
            }
            if (cur == null || wd == null) return "天气查询失败：天气源返回格式异常";
            if (area == null) area = "";
            String curDesc = weatherZh(firstValueObj(cur.optJSONArray("weatherDesc")));
            String dayDesc = todayHourDesc(wd);
            String min = wd.optString("mintempC", "?");
            String max = wd.optString("maxtempC", "?");
            String rain = maxRainChance(wd);
            StringBuilder sb = new StringBuilder();
            if (dayIdx == 0) {
                sb.append("实时天气（").append(area).append("，今天）：")
                        .append(curDesc.isEmpty() ? dayDesc : curDesc)
                        .append("，当前 ").append(cur.optString("temp_C", "?")).append("℃")
                        .append("，体感 ").append(cur.optString("FeelsLikeC", "?")).append("℃")
                        .append("；今天 ").append(min).append("~").append(max).append("℃")
                        .append("，降雨概率 ").append(rain.isEmpty() ? "暂无数据" : rain)
                        .append("，湿度 ").append(cur.optString("humidity", "?")).append("%")
                        .append("，风速 ").append(cur.optString("windspeedKmph", "?")).append("km/h。");
            } else {
                String label = dayIdx == 1 ? "明天" : "后天";
                sb.append("天气预报（").append(area).append("，").append(label).append("）：")
                        .append(dayDesc).append("，").append(min).append("~").append(max).append("℃")
                        .append("，降雨概率 ").append(rain.isEmpty() ? "暂无数据" : rain).append("。");
            }
            return sb.toString();
        } catch (Throwable t) {
            DiagLog.w("LX04Search", "weather failed: " + t.getClass().getSimpleName());
            return "天气查询失败，请稍后再试";
        }
    }

    private static String extractCity(String q) {
        String s = q;
        for (int i = 0; i < 6; i++) {
            String n = s.replaceFirst("^(小爱同学|小爱|大爱|请问|请|帮我|麻烦|帮我查一下|帮我查|查一下|查查|查询|搜索一下|搜索|搜一下|联网搜索|看看|今天|今日|现在|目前|实时)+", "").trim();
            if (n.equals(s)) break;
            s = n;
        }
        Matcher m = Pattern.compile("([\\u4e00-\\u9fa5]{2,10}?)(?:今天|今日|明天|后天|现在|目前|实时)?(?:的)?(?:天气|气温|温度|下雨|下雪|冷不冷|热不热|空气质量|雾霾)").matcher(s);
        if (m.find()) {
            String c = m.group(1).replaceAll("^(这里|本地|我们|我这|我这边|这边|一下|的)+", "").trim();
            if (!c.isEmpty() && !c.matches("今天|今日|明天|后天|现在|目前|实时|这里|本地|我们|天气")) return c;
        }
        return "";
    }

    /** ip-api 中文定位，返回 {城市/地区, lat, lon}；失败返回 null。 */
    private static String[] ipLocation() {
        try {
            String j = httpGet("http://ip-api.com/json/?lang=zh-CN&fields=status,country,regionName,city,lat,lon", 4000, "zh");
            JSONObject o = new JSONObject(j);
            if (!"success".equals(o.optString("status", ""))) return null;
            String city = o.optString("city", "").trim();
            String region = o.optString("regionName", "").trim();
            String area = city.isEmpty() ? region : city;
            if (area.isEmpty()) area = o.optString("country", "");
            String lat = o.optString("lat", "");
            String lon = o.optString("lon", "");
            if (lat.isEmpty() || lon.isEmpty()) return null;
            return new String[]{area, lat, lon};
        } catch (Throwable t) {
            DiagLog.w("LX04Search", "ip location failed: " + t.getClass().getSimpleName());
            return null;
        }
    }

    private static JSONObject firstObj(JSONArray a) {
        return a == null || a.length() == 0 ? null : a.optJSONObject(0);
    }

    private static String firstValue(JSONArray a) {
        if (a == null || a.length() == 0) return "";
        JSONObject o = a.optJSONObject(0);
        return o == null ? "" : o.optString("value", "");
    }

    private static String firstValueObj(JSONArray a) {
        return firstValue(a);
    }

    private static String todayHourDesc(JSONObject wd) {
        try {
            JSONArray hs = wd.optJSONArray("hourly");
            if (hs != null && hs.length() > 0) {
                JSONObject h = hs.optJSONObject(Math.min(4, hs.length() - 1));
                if (h != null) return weatherZh(firstValueObj(h.optJSONArray("weatherDesc")));
            }
        } catch (Throwable ignored) {}
        return "";
    }

    private static String maxRainChance(JSONObject wd) {
        try {
            JSONArray hs = wd.optJSONArray("hourly");
            if (hs == null) return "";
            int max = -1;
            for (int i = 0; i < hs.length(); i++) {
                JSONObject h = hs.optJSONObject(i);
                if (h == null) continue;
                String s = h.optString("chanceofrain", "").replace("%", "").trim();
                try { max = Math.max(max, Integer.parseInt(s)); } catch (Throwable ignored) {}
            }
            return max >= 0 ? max + "%" : "";
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static String weatherZh(String desc) {
        if (desc == null) return "";
        String d = desc.toLowerCase(Locale.ROOT);
        if (d.contains("thunder")) return "雷阵雨";
        if (d.contains("heavy rain")) return "大雨";
        if (d.contains("moderate rain")) return "中雨";
        if (d.contains("light rain") || d.contains("patchy rain") || d.contains("drizzle")) return "小雨";
        if (d.contains("snow") || d.contains("sleet") || d.contains("blizzard")) return "雪";
        if (d.contains("fog") || d.contains("mist")) return "雾";
        if (d.contains("smoke") || d.contains("haze")) return "霾";
        if (d.contains("overcast")) return "阴";
        if (d.contains("cloudy")) return "多云";
        if (d.contains("sunny") || d.contains("clear")) return "晴";
        if (d.contains("wind")) return "大风";
        return desc.trim();
    }

    // ------------------------------------------------------------------ news
    private static boolean isNewsQuery(String q) {
        if (q == null) return false;
        if (q.contains("新闻联播") || q.startsWith("播放") || q.startsWith("放") || q.startsWith("听")) return false;
        String l = q.toLowerCase(Locale.ROOT);
        if (l.contains("latest news") || l.contains("breaking news") || l.contains("news today")
                || l.contains("headlines") || l.contains("latest updates")) return true;
        if (q.contains("最新新闻") || q.contains("热点新闻") || q.contains("今日热点") || q.contains("今日新闻")
                || q.contains("最新消息") || q.contains("最新动态") || q.contains("最新进展") || q.contains("最近新闻")
                || q.contains("新闻快讯") || q.contains("热搜") || q.contains("今日热搜")
                || q.contains("今天发生了什么") || q.contains("今天有什么新闻") || q.contains("有什么新闻")
                || q.contains("新闻有哪些")) return true;
        return q.matches(".*(最新|今天|今日|最近).*(热点|新闻|头条).*") || q.matches("^(热点|新闻|头条|热搜)$");
    }

    private static String extractNewsKeywords(String q) {
        String s = q == null ? "" : q.trim();
        for (int i = 0; i < 4; i++) {
            String n = s.replaceFirst("^(小爱同学|小爱|大爱|请问|请|帮我|麻烦|帮我查一下|帮我查|查一下|查查|查询|搜索一下|搜索|搜一下|联网搜索|看看|今天|今日|现在|目前|最近)+", "").trim();
            if (n.equals(s)) break;
            s = n;
        }
        s = s.replaceAll("(?i)(latest news|breaking news|news today|top news|headlines|latest updates|news)", " ");
        s = s.replaceAll("(最新新闻|最新消息|最新动态|最新进展|最新|热点新闻|今日热点|热点|热搜|头条新闻|新闻快讯|新闻|消息|动态|资讯|有哪些|有什么|是什么|今天发生了什么|发生了什么|吗|呀|吧)", " ");
        s = s.replaceAll("[。.!！?？，,、:：\\s]+", " ").trim();
        s = s.replaceAll("^[的\\s]+|[的\\s]+$", "").trim();
        return s;
    }

    private static List<Item> newsItems(String q, int n) {
        List<Item> out = new ArrayList<>();
        String kw = extractNewsKeywords(q);
        boolean english = !kw.isEmpty() && !containsCjk(kw) && kw.matches(".*[A-Za-z].*");
        if (english) {
            try {
                out = hnSearch(kw, n);
            } catch (Throwable t) {
                DiagLog.w("LX04Search", "hn failed: " + t.getClass().getSimpleName());
            }
            if (out.size() < n) {
                try {
                    List<Item> b = bingRss(kw + " news", n, "en");
                    addUnique(out, b, n);
                } catch (Throwable t) {
                    DiagLog.w("LX04Search", "bing en news failed: " + t.getClass().getSimpleName());
                }
            }
            return out;
        }
        if (kw.isEmpty() || kw.matches("^(新闻|热点|头条|资讯|消息)$")) {
            try {
                out = chinanews(n);
            } catch (Throwable t) {
                DiagLog.w("LX04Search", "chinanews failed: " + t.getClass().getSimpleName());
            }
            if (out.size() < n) {
                try {
                    addUnique(out, sinaRoll(n), n);
                } catch (Throwable t) {
                    DiagLog.w("LX04Search", "sina roll failed: " + t.getClass().getSimpleName());
                }
            }
            return out;
        }
        // 中文关键词新闻：先从中新网即时新闻按词过滤，再用必应补足
        try {
            List<Item> all = chinanews(30);
            String[] tokens = kw.split("\\s+");
            for (Item it : all) {
                String hay = (it.title + " " + it.snippet).toLowerCase(Locale.ROOT);
                boolean hit = false;
                for (String tk : tokens) {
                    if (tk.length() >= 2 && hay.contains(tk.toLowerCase(Locale.ROOT))) { hit = true; break; }
                }
                if (hit) out.add(it);
                if (out.size() >= n) break;
            }
        } catch (Throwable t) {
            DiagLog.w("LX04Search", "chinanews filter failed: " + t.getClass().getSimpleName());
        }
        if (out.size() < n) {
            try {
                // 用原始问句交给必应；不要追加“最新”等词，否则“小米SU7最新消息”这类查询会退化成品牌官网导航页。
                addUnique(out, bingRss(q, n, "zh"), n);
            } catch (Throwable t) {
                DiagLog.w("LX04Search", "bing zh news failed: " + t.getClass().getSimpleName());
            }
        }
        return out;
    }

    private static List<Item> hnSearch(String keyword, int n) throws Exception {
        String url = "https://hn.algolia.com/api/v1/search_by_date?tags=story&hitsPerPage=" + Math.min(20, n + 4);
        if (keyword != null && !keyword.trim().isEmpty()) url += "&query=" + enc(keyword.trim());
        String json = httpGet(url, 6000, "en");
        JSONObject o = new JSONObject(json);
        JSONArray hits = o.optJSONArray("hits");
        List<Item> out = new ArrayList<>();
        if (hits == null) return out;
        long now = System.currentTimeMillis() / 1000L;
        for (int i = 0; i < hits.length() && out.size() < n; i++) {
            JSONObject h = hits.optJSONObject(i);
            if (h == null) continue;
            String title = h.optString("title", "").trim();
            if (title.isEmpty()) continue;
            String link = h.optString("url", "").trim();
            if (link.isEmpty()) link = "https://news.ycombinator.com/item?id=" + h.optString("objectID", "");
            long ts = h.optLong("created_at_i", 0L);
            if (ts > 0 && now - ts > 14L * 86400L) continue;
            Item it = new Item();
            it.title = title;
            it.link = link;
            String date = ts > 0 ? new SimpleDateFormat("MM-dd HH:mm", Locale.CHINA).format(new Date(ts * 1000L)) : "";
            int points = h.optInt("points", 0);
            it.snippet = "来源：Hacker News" + (date.isEmpty() ? "" : " · " + date) + (points > 0 ? " · " + points + " 热度" : "");
            out.add(it);
        }
        return out;
    }

    private static List<Item> chinanews(int n) throws Exception {
        String xml = httpGet("https://www.chinanews.com.cn/rss/scroll-news.xml", 6500, "zh");
        List<Item> parsed = parseRss(xml);
        List<Item> out = new ArrayList<>();
        for (Item it : parsed) {
            if (it.title.isEmpty() || it.link.isEmpty()) continue;
            String meta = it.snippet; // parseRss v1.3: snippet 前缀已含来源
            if (!it.snippet.startsWith("来源：")) {
                String prefix = "来源：中新网";
                it.snippet = (prefix + " " + meta).trim();
            } else {
                it.snippet = "来源：中新网 · " + it.snippet;
            }
            out.add(it);
            if (out.size() >= n) break;
        }
        return out;
    }

    private static List<Item> sinaRoll(int n) throws Exception {
        String url = "https://feed.mix.sina.com.cn/api/roll/get?pageid=153&lid=2516&num=" + Math.min(10, Math.max(3, n)) + "&page=1";
        String json = httpGet(url, 6000, "zh");
        JSONObject o = new JSONObject(json).optJSONObject("result");
        JSONArray data = o == null ? null : o.optJSONArray("data");
        List<Item> out = new ArrayList<>();
        if (data == null) return out;
        for (int i = 0; i < data.length() && out.size() < n; i++) {
            JSONObject it = data.optJSONObject(i);
            if (it == null) continue;
            String title = it.optString("title", "").trim();
            String link = it.optString("url", "").trim();
            if (title.isEmpty() || link.isEmpty()) continue;
            long ctime = it.optLong("ctime", 0L);
            Item row = new Item();
            row.title = title;
            row.link = link;
            String date = ctime > 0 ? new SimpleDateFormat("MM-dd HH:mm", Locale.CHINA).format(new Date(ctime * 1000L)) : "";
            row.snippet = "来源：新浪新闻" + (date.isEmpty() ? "" : " · " + date);
            out.add(row);
        }
        return out;
    }

    private static void addUnique(List<Item> out, List<Item> more, int limit) {
        if (more == null) return;
        Set<String> seen = new HashSet<>();
        for (Item it : out) seen.add(normTitle(it.title));
        for (Item it : more) {
            if (out.size() >= limit) break;
            String k = normTitle(it.title);
            if (k.isEmpty() || seen.contains(k)) continue;
            seen.add(k);
            out.add(it);
        }
    }

    private static String normTitle(String s) {
        if (s == null) return "";
        return s.toLowerCase(Locale.ROOT).replaceAll("[\\s\\-_:：,，。.!！?？|]+", "");
    }

    // ------------------------------------------------------------------ bing rss
    private static List<Item> bingRss(String q, int n, String lang) throws Exception {
        boolean zh = "zh".equals(lang);
        String url = "https://cn.bing.com/search?format=rss&count=" + Math.min(10, n + 3)
                + "&mkt=" + (zh ? "zh-CN" : "en-US")
                + "&setlang=" + (zh ? "zh-Hans" : "en-US")
                + "&cc=" + (zh ? "CN" : "US")
                + "&q=" + enc(q);
        String xml = httpGet(url, 7000, lang);
        List<Item> parsed = parseRss(xml);
        List<Item> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (Item it : parsed) {
            if (it.title.isEmpty() || it.link.isEmpty()) continue;
            if (looksLikeHomepage(it.link)) continue;
            String k = normTitle(it.title);
            if (k.length() < 2 || seen.contains(k)) continue;
            seen.add(k);
            out.add(it);
            if (out.size() >= n) break;
        }
        return out;
    }

    private static boolean looksLikeHomepage(String link) {
        try {
            URL u = new URL(link);
            String p = u.getPath();
            if (p == null || p.isEmpty() || "/".equals(p)) return true;
            String lp = p.toLowerCase(Locale.ROOT);
            if (lp.startsWith("/about") || lp.contains("/about/") || lp.startsWith("/search")
                    || lp.equals("/index.html") || lp.equals("/index.htm")) return true;
            return false;
        } catch (Throwable t) {
            return false;
        }
    }

    // ------------------------------------------------------------------ HTTP
    private static String httpGet(String urlStr, int timeoutMs, String lang) throws Exception {
        HttpURLConnection conn = null;
        try {
            TimedWork.check();
            URL u = new URL(urlStr);
            conn = (HttpURLConnection) u.openConnection();
            conn.setConnectTimeout(4500);
            conn.setReadTimeout(timeoutMs);
            conn.setInstanceFollowRedirects(true);
            conn.setRequestMethod("GET");
            conn.setRequestProperty("User-Agent", UA);
            boolean zh = !"en".equals(lang);
            conn.setRequestProperty("Accept-Language", zh ? "zh-CN,zh;q=0.9,en;q=0.6" : "en-US,en;q=0.9,zh-CN;q=0.5");
            conn.setRequestProperty("Accept", "text/html,application/xhtml+xml,application/xml,application/json;q=0.9,*/*;q=0.8");
            conn.setRequestProperty("Accept-Encoding", "gzip");
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) {
                InputStream es = conn.getErrorStream();
                if (es != null) try { es.close(); } catch (Throwable ignored) {}
                throw new IOException("HTTP " + code);
            }
            InputStream in = conn.getInputStream();
            if (in == null) throw new IOException("empty response");
            String encHdr = conn.getContentEncoding();
            if (encHdr != null && encHdr.toLowerCase(Locale.ROOT).contains("gzip")) {
                in = new GZIPInputStream(in);
            }
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int len, total = 0;
            while ((len = in.read(buf)) > 0) {
                TimedWork.check();
                bos.write(buf, 0, len);
                total += len;
                if (total > 900_000) break;
            }
            in.close();
            String charset = "UTF-8";
            String ct = conn.getContentType();
            if (ct != null) {
                String lct = ct.toLowerCase(Locale.ROOT);
                if (lct.contains("gbk")) charset = "GBK";
                else if (lct.contains("gb2312")) charset = "GB2312";
            }
            return new String(bos.toByteArray(), charset);
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    // ------------------------------------------------------------------ parsers
    private static List<Item> parseRss(String xml) {
        List<Item> out = new ArrayList<>();
        if (xml == null) return out;
        Matcher m = Pattern.compile("(?is)<item>(.*?)</item>").matcher(xml);
        while (m.find() && out.size() < 40) {
            String block = m.group(1);
            Item it = new Item();
            it.title = tag(block, "title");
            it.link = tag(block, "link");
            it.snippet = tag(block, "description");
            String pub = tag(block, "pubDate");
            if (!pub.isEmpty() && it.snippet.isEmpty()) it.snippet = pub;
            if (it.title != null && !it.title.isEmpty() && it.link != null && !it.link.isEmpty()) out.add(it);
        }
        return out;
    }

    private static String tag(String block, String name) {
        Matcher m = Pattern.compile("(?is)<" + name + "[^>]*>(.*?)</" + name + ">").matcher(block);
        if (!m.find()) return "";
        String s = m.group(1);
        s = s.replace("<![CDATA[", "").replace("]]>", "");
        return htmlDecode(stripTags(s)).trim();
    }

    private static List<Item> parseDdgHtml(String html) {
        List<Item> out = new ArrayList<>();
        if (html == null) return out;
        Matcher m = Pattern.compile("(?is)<a[^>]*class=\"[^\"]*result__a[^\"]*\"[^>]*href=\"([^\"]+)\"[^>]*>(.*?)</a>").matcher(html);
        Matcher s = Pattern.compile("(?is)<a[^>]*class=\"[^\"]*result__snippet[^\"]*\"[^>]*>(.*?)</a>").matcher(html);
        List<String> snippets = new ArrayList<>();
        while (s.find() && snippets.size() < 20) snippets.add(htmlDecode(stripTags(s.group(1))).trim());
        int idx = 0;
        while (m.find() && out.size() < 12) {
            Item it = new Item();
            it.link = htmlDecode(m.group(1));
            it.title = htmlDecode(stripTags(m.group(2))).trim();
            it.snippet = idx < snippets.size() ? snippets.get(idx) : "";
            idx++;
            if (!it.title.isEmpty()) out.add(it);
        }
        return out;
    }

    private static String formatResults(String q, List<Item> items, int n) {
        StringBuilder sb = new StringBuilder();
        sb.append("联网搜索「").append(q).append("」结果：\n");
        int k = 0;
        Set<String> seen = new HashSet<>();
        for (Item it : items) {
            if (k >= n) break;
            String nt = normTitle(it.title);
            if (nt.isEmpty() || seen.contains(nt)) continue;
            seen.add(nt);
            k++;
            sb.append(k).append(". ").append(oneLine(it.title)).append("\n");
            if (it.snippet != null && !it.snippet.isEmpty()) sb.append("   ").append(oneLine(it.snippet)).append("\n");
            if (it.link != null && !it.link.isEmpty()) sb.append("   ").append(it.link).append("\n");
        }
        String out = sb.toString().trim();
        return out.length() > 4500 ? out.substring(0, 4500) + "…" : out;
    }

    private static boolean containsCjk(String s) {
        if (s == null) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= '\u4e00' && c <= '\u9fff') return true;
        }
        return false;
    }

    private static String stripTags(String s) {
        if (s == null) return "";
        return s.replaceAll("(?s)<[^>]+>", " ");
    }

    private static String oneLine(String s) {
        if (s == null) return "";
        String t = s.replaceAll("\\s+", " ").trim();
        return t.length() > 260 ? t.substring(0, 260) + "…" : t;
    }

    private static String htmlDecode(String s) {
        if (s == null) return "";
        return s.replace("&nbsp;", " ").replace("&amp;", "&").replace("&lt;", "<")
                .replace("&gt;", ">").replace("&quot;", "\"").replace("&#39;", "'")
                .replace("&#x27;", "'").replace("&ldquo;", "“").replace("&rdquo;", "”");
    }

    private static String extractJsonString(String json, String key) {
        if (json == null) return null;
        Matcher m = Pattern.compile("\"" + key + "\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"").matcher(json);
        if (!m.find()) return null;
        return unescapeJson(m.group(1));
    }

    private static String unescapeJson(String s) {
        try { return new org.json.JSONArray("[\"" + s + "\"]").getString(0); } catch (Throwable t) { return s; }
    }

    private static String enc(String s) {
        try { return URLEncoder.encode(s == null ? "" : s, "UTF-8"); } catch (Throwable t) { return ""; }
    }
}
