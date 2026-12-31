package com.lx04.ai;

import android.os.SystemClock;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;

/** Streamable HTTP client restricted to a single read-only computer status operation. */
public final class McpClient {
    private static final String TAG = "LX04Mcp";
    public static final String PREFIX = "pc_";
    public static final String DEFAULT_URL = "https://192.0.2.20:8765/mcp";
    // Discovery runs while building the tool list for an AI request.  Keep an
    // offline computer from adding a long delay to otherwise local commands.
    private static final int CONNECT_MS = 2500;
    private static final int LIST_READ_MS = 2500;
    private static final int CALL_READ_MS = 30000;
    private static final long CACHE_TTL_MS = 5 * 60 * 1000L;
    private static final long FAIL_TTL_MS = 2 * 60 * 1000L;
    static final int LIST_BYTES = 256 * 1024;
    static final int STATUS_BYTES = 32 * 1024;

    private static final class TooLarge extends IOException {}

    public static class TestResult {
        public boolean ok;
        public String message;
        public String error;
        public final List<String> tools = new ArrayList<>();
    }

    private static class Cache {
        String key;
        long at;
        long ttl;
        List<AiTools.ToolDef> tools = Collections.emptyList();
    }

    private static volatile Cache cache;
    private static volatile int generation;

    private McpClient() {}

    public static synchronized void invalidate() {
        ++generation;
        cache = null;
    }

    public static String normalizeUrl(String raw) {
        String u = raw == null ? "" : raw.trim();
        if (u.isEmpty()) return "";
        String lower = u.toLowerCase(Locale.ROOT);
        if (u.contains("://")) {
            if (!lower.startsWith("http://") && !lower.startsWith("https://")) return "";
        } else {
            u = "https://" + u;
        }
        while (u.endsWith("/") && u.length() > 8) u = u.substring(0, u.length() - 1);
        try {
            URL parsed = new URL(u);
            if (parsed.getHost().trim().isEmpty() || parsed.getUserInfo() != null || parsed.getRef() != null || parsed.getQuery() != null
                    || parsed.getPort() > 65535 || parsed.getPort() == 0) return "";
            parsed.toURI();
            return u;
        } catch (Exception e) { return ""; }
    }

    static final String STATUS = "pc_get_system_info";

    static boolean allowed(String name, JSONObject args) {
        return STATUS.equals(name) && args != null && args.length() == 0;
    }

    static boolean secureTransport(String url, String token) {
        return url.regionMatches(true, 0, "https://", 0, 8)
                || (url.regionMatches(true, 0, "http://", 0, 7) && (token == null || token.trim().isEmpty()));
    }

    private static String cacheKey(String url, String token) {
        String t = token == null ? "" : token.trim();
        return url + "\n" + t;
    }

    private static boolean enabled(Cfg s) {
        return s != null && s.mcpEnabled && !normalizeUrl(s.mcpUrl).isEmpty();
    }

    /** 返回给 AI 的 pc_ 工具列表（带缓存；失败时返回空列表，不打断本地对话）。 */
    public static List<AiTools.ToolDef> toolDefs(Cfg s) {
        if (!enabled(s)) return Collections.emptyList();
        String url = normalizeUrl(s.mcpUrl);
        String key = cacheKey(url, s.mcpToken);
        long now = SystemClock.elapsedRealtime();
        int gen = generation;
        Cache existing = cache;
        if (existing != null && key.equals(existing.key) && now - existing.at < existing.ttl)
            return existing.tools;
        try {
            JSONObject resp = rpc(url, s.mcpToken, 1, "tools/list", new JSONObject(), LIST_READ_MS);
            List<AiTools.ToolDef> list = parseTools(resp);
            Cache c = new Cache();
            c.key = key;
            c.at = now;
            c.ttl = CACHE_TTL_MS;
            c.tools = Collections.unmodifiableList(list);
            synchronized (McpClient.class) {
                if (gen != generation) return Collections.emptyList();
                cache = c;
            }
            DiagLog.i(TAG, "tools/list ok count=" + list.size());
            return c.tools;
        } catch (Throwable t) {
            if (Thread.currentThread().isInterrupted()) return Collections.emptyList();
            DiagLog.w(TAG, "tools/list failed " + t.getClass().getSimpleName());
            Cache c = new Cache();
            c.key = key;
            c.at = now;
            c.ttl = FAIL_TTL_MS;
            synchronized (McpClient.class) {
                if (gen != generation) return Collections.emptyList();
                cache = c;
            }
            return c.tools;
        }
    }

    private static List<AiTools.ToolDef> parseTools(JSONObject resp) throws Exception {
        JSONObject err = resp.optJSONObject("error");
        if (err != null) throw new IOException("工具发现失败");
        JSONObject result = resp.optJSONObject("result");
        JSONArray arr = result == null ? null : result.optJSONArray("tools");
        List<AiTools.ToolDef> out = new ArrayList<>();
        if (arr == null) throw new IOException("电脑 MCP 工具列表格式无效");
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            String name = o.optString("name", "").trim();
            if (!"get_system_info".equals(name)) continue;
            AiTools.ToolDef t = new AiTools.ToolDef();
            t.name = STATUS;
            t.description = "仅查询电脑系统状态，无参数。";
            t.schema = new JSONObject().put("type", "object").put("properties", new JSONObject());
            out.add(t);
            break;
        }
        return out;
    }

    /** 执行一个带 pc_ 前缀的工具，返回可直接交给模型的文本结果。 */
    public static String execute(Cfg s, String prefixedName, JSONObject args) {
        if (!allowed(prefixedName, args)) throw new AiTools.Failure("仅允许无参数的电脑系统状态查询");
        if (s == null || !s.tools || !s.mcpEnabled) throw new AiTools.Failure("电脑 MCP 未启用");
        String url = normalizeUrl(s.mcpUrl);
        if (url.isEmpty()) throw new AiTools.Failure("电脑 MCP 地址未配置");
        String remote = prefixedName.substring(PREFIX.length());
        long t0 = SystemClock.elapsedRealtime();
        try {
            JSONObject params = new JSONObject();
            params.put("name", remote);
            params.put("arguments", args == null ? new JSONObject() : args);
            JSONObject resp = rpc(url, s.mcpToken, 1, "tools/call", params, CALL_READ_MS);
            JSONObject result = resp.optJSONObject("result");
            if (result == null || result.optBoolean("isError")) throw new AiTools.Failure("电脑状态查询失败");
            String summary = statusSummary(result);
            DiagLog.i(TAG, "status returned ms=" + (SystemClock.elapsedRealtime() - t0));
            return summary;
        } catch (AiTools.Failure e) {
            throw e;
        } catch (TooLarge e) {
            throw new AiTools.Failure("电脑状态响应过大，请在电脑上查看");
        } catch (Exception e) {
            throw new AiTools.Failure("电脑状态查询失败，请检查连接和设置");
        }
    }

    static String statusSummary(JSONObject result) throws Exception {
        JSONObject info = result.optJSONObject("structuredContent");
        JSONArray content = result.optJSONArray("content");
        for (int i = 0; info == null && content != null && i < content.length(); i++) {
            JSONObject item = content.optJSONObject(i);
            if (item == null || !"text".equals(item.optString("type"))) continue;
            String raw = item.optString("text", "").trim();
            if (raw.startsWith("{")) info = new JSONObject(raw);
        }
        if (info == null) throw new AiTools.Failure("电脑已连接，但未返回可确认的系统状态");
        StringBuilder summary = new StringBuilder("电脑已连接");
        for (String field : new String[]{"os", "platform", "os_name", "system"}) {
            String os = info.optString(field, "");
            if (os.matches("(?i)(?:Microsoft )?(?:Windows|Linux|macOS)(?: [0-9.]{1,10})?")) {
                summary.append("，系统 ").append(os);
                break;
            }
        }
        for (String field : new String[]{"cpu_count", "processor_count", "logical_processors", "cpu_cores"}) {
            int count = info.optInt(field, -1);
            if (count > 0 && count < 4096) { summary.append("，处理器数量 ").append(count); break; }
        }
        for (String field : new String[]{"memory_gb", "total_memory_gb", "ram_gb"}) {
            double gb = info.optDouble(field, -1);
            if (gb > 0 && gb <= 1048576) { summary.append("，内存 ").append(Math.round(gb)).append(" GB"); break; }
        }
        return summary.toString();
    }

    /** 设置页“测试电脑 MCP”：直接请求 tools/list，返回工具清单。 */
    public static TestResult test(Cfg s) {
        TestResult r = new TestResult();
        if (s == null) {
            r.error = "配置为空";
            return r;
        }
        String url = normalizeUrl(s.mcpUrl);
        if (url.isEmpty()) {
            r.error = "请填写电脑 MCP 地址";
            return r;
        }
        try {
            JSONObject resp = rpc(url, s.mcpToken, 1, "tools/list", new JSONObject(), LIST_READ_MS);
            List<AiTools.ToolDef> defs = parseTools(resp);
            if (defs.isEmpty()) {
                r.error = "电脑 MCP 已连接，但未提供允许的系统状态查询";
                return r;
            }
            r.ok = true;
            for (AiTools.ToolDef t : defs) r.tools.add(t.name);
            StringBuilder sb = new StringBuilder();
            sb.append("已连接电脑 MCP，共 ").append(defs.size()).append(" 个工具：");
            for (int i = 0; i < defs.size(); i++) {
                if (i > 0) sb.append("、");
                sb.append(defs.get(i).name);
            }
            r.message = sb.toString();
            return r;
        } catch (TooLarge e) {
            r.error = "电脑工具清单响应过大";
            return r;
        } catch (Throwable t) {
            r.error = secureTransport(url, s.mcpToken) ? "电脑 MCP 连接或工具发现失败" : "MCP Token 必须使用 HTTPS";
            return r;
        }
    }

    // ------------------------------------------------------------------ JSON-RPC / HTTP
    private static JSONObject rpc(String url, String token, int id, String method, JSONObject params, int readMs) throws Exception {
        JSONObject body = new JSONObject();
        body.put("jsonrpc", "2.0");
        body.put("id", id);
        body.put("method", method);
        body.put("params", params == null ? new JSONObject() : params);
        String payload = body.toString();
        // tools/call can have side effects. Never replay a request after an uncertain failure.
        int limit = "tools/list".equals(method) ? LIST_BYTES : STATUS_BYTES;
        return TimedWork.run(readMs + CONNECT_MS, () -> rpcOnce(url, token, payload, readMs, id, limit));
    }

    private static JSONObject rpcOnce(String urlStr, String token, String payload, int readMs, int id, int limit) throws Exception {
        TimedWork.check();
        HttpURLConnection conn = null;
        try {
            if (!secureTransport(urlStr, token)) throw new IOException("MCP Token 必须使用 HTTPS");
            URL u = new URL(urlStr);
            conn = (HttpURLConnection) u.openConnection();
            conn.setConnectTimeout(CONNECT_MS);
            conn.setReadTimeout(readMs);
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setInstanceFollowRedirects(false);
            conn.setUseCaches(false);
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            conn.setRequestProperty("Accept", "application/json, text/event-stream");
            conn.setRequestProperty("Accept-Encoding", "identity");
            conn.setRequestProperty("User-Agent", "DaAiAI/" + BuildConfig.VERSION_NAME + " (LX04-MCP)");
            String tk = token == null ? "" : token.trim();
            if (!tk.isEmpty()) conn.setRequestProperty("Authorization", "Bearer " + tk);
            byte[] bytes = payload.getBytes(StandardCharsets.UTF_8);
            conn.setFixedLengthStreamingMode(bytes.length);
            TimedWork.check();
            OutputStream os = conn.getOutputStream();
            try {
                TimedWork.check();
                os.write(bytes);
                os.flush();
            } finally {
                os.close();
            }
            int code = conn.getResponseCode();
            InputStream is = (code >= 200 && code < 300) ? conn.getInputStream() : conn.getErrorStream();
            if (code == 401 || code == 403) {
                throw new IOException("MCP 鉴权失败（HTTP " + code + "），请检查 Token");
            }
            if (code < 200 || code >= 300) {
                throw new IOException("HTTP " + code);
            }
            if (conn.getContentLengthLong() > limit) throw new TooLarge();
            String type = conn.getContentType();
            if (type != null && type.toLowerCase(Locale.ROOT).contains("text/event-stream")) {
                try (InputStream stream = is) { return readEvents(stream, id, limit); }
            }
            String text = readAll(is, limit).trim();
            if (text.startsWith("{")) {
                JSONObject response = new JSONObject(text);
                if (isResponse(response, id)) return response;
                throw new IOException("电脑 MCP 响应 ID 或格式不匹配");
            }
            return readEvents(new java.io.ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8)), id, limit);
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static boolean isResponse(JSONObject o, int id) {
        Object actual = o.opt("id");
        return "2.0".equals(o.opt("jsonrpc")) && (actual instanceof Integer || actual instanceof Long)
                && ((Number) actual).longValue() == id
                && (o.has("result") != o.has("error"))
                && (o.optJSONObject("result") != null || o.optJSONObject("error") != null);
    }

    /** Stop at the matching SSE reply. Do not wait for EOF on a keep-alive stream. */
    static JSONObject readEvents(InputStream stream, int id, int limit) throws Exception {
        if (stream == null) throw new IOException("电脑 MCP 返回空响应");
        byte[] buf = new byte[8192];
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        StringBuilder data = new StringBuilder();
        int total = 0;
        while (true) {
            TimedWork.check();
            int n = stream.read(buf);
            if (n < 0) {
                // Accept a final line with no terminating blank line.
                buf[0] = buf[1] = '\n';
            }
            for (int i = 0; i < (n < 0 ? 2 : n); i++) {
                if (n >= 0 && ++total > limit) throw new TooLarge();
                if (buf[i] != '\n') {
                    if (line.size() >= limit) throw new TooLarge();
                    if (buf[i] != '\r') line.write(buf[i]);
                    continue;
                }
                String field = line.toString("UTF-8");
                line.reset();
                if (field.startsWith("data:")) {
                    if (data.length() > 0) data.append('\n');
                    if (data.length() + field.length() - 5 > limit) throw new TooLarge();
                    data.append(field.substring(5).trim());
                } else if (field.isEmpty() && data.length() > 0) {
                    String event = data.toString().trim();
                    data.setLength(0);
                    if (!event.startsWith("{")) continue;
                    JSONObject o = new JSONObject(event);
                    if (isResponse(o, id)) return o;
                }
            }
            if (n < 0) throw new IOException("电脑 MCP 未返回匹配的响应");
        }
    }

    static String readAll(InputStream is, int limit) throws Exception {
        if (is == null) return "";
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        int total = 0;
        try {
            while ((n = is.read(buf)) > 0) {
                TimedWork.check();
                total += n;
                if (total > limit) throw new TooLarge();
                bos.write(buf, 0, n);
            }
        } finally {
            try { is.close(); } catch (Throwable ignored) {}
        }
        return new String(bos.toByteArray(), StandardCharsets.UTF_8);
    }
}
