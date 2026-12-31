package com.lx04.ai;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Build;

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
 * One-shot local reminders ("1分钟后叫我" / "明天七点提醒我...").
 *
 * Stored as JSON in SharedPreferences and scheduled with AlarmManager(RTC_WAKEUP).
 * ReminderReceiver wakes the screen, plays a short alarm tone and sends the reminder
 * through stock Mico TTS (ai_tts_request) when the alarm fires.
 */
public final class Reminders {
    public static final String ACTION_FIRE = "com.lx04.ai.action.REMINDER_FIRE";
    public static final String EXTRA_ID = "reminder_id";

    private static final String PREF = "daai_reminders";
    private static final String KEY_ITEMS = "items";
    static final long MAX_AHEAD_MS = 30L * 24L * 3600L * 1000L;
    private static final long MIN_AHEAD_MS = 800L;

    public static class Item {
        public long id;
        public long triggerAt;
        public String message;
        boolean sending;
        int failures;
        long retryAt;

        boolean automatic() { return !sending && failures < 4; }
        boolean due(long now) { return automatic() && triggerAt <= now && retryAt <= now; }
    }

    public static class Parsed {
        public long triggerAt;
        public String message;
        public boolean relative;
        public int delaySeconds;
    }

    private Reminders() {}

    // ------------------------------------------------------------------ storage / scheduling
    public static synchronized List<Item> load(Context ctx) {
        List<Item> out = new ArrayList<>();
        if (ctx == null) return out;
        try {
            SharedPreferences sp = ctx.getApplicationContext().getSharedPreferences(PREF, Context.MODE_PRIVATE);
            String raw = sp.getString(KEY_ITEMS, "");
            if (raw == null || raw.trim().isEmpty()) return out;
            JSONArray arr = new JSONArray(raw);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                Item it = new Item();
                it.id = o.optLong("id", 0L);
                it.triggerAt = o.optLong("triggerAt", 0L);
                it.message = o.optString("message", "到时间了");
                it.sending = o.optBoolean("sending");
                it.failures = o.optInt("failures");
                it.retryAt = o.optLong("retryAt");
                if (it.id > 0L && it.triggerAt > 0L) out.add(it);
            }
        } catch (Exception e) {
            throw new IllegalStateException("提醒列表读取失败，未覆盖已有提醒", e);
        }
        sort(out);
        return out;
    }

    private static void save(Context ctx, List<Item> items) {
        if (ctx == null) return;
        try {
            JSONArray arr = new JSONArray();
            for (Item it : items) {
                JSONObject o = new JSONObject();
                o.put("id", it.id);
                o.put("triggerAt", it.triggerAt);
                o.put("message", it.message == null ? "" : it.message);
                if (it.sending) o.put("sending", true);
                if (it.failures > 0) o.put("failures", it.failures);
                if (it.retryAt > 0) o.put("retryAt", it.retryAt);
                arr.put(o);
            }
            // A reminder is a durable user action.  Commit synchronously before
            // arming AlarmManager so a process kill cannot leave an alarm with no
            // corresponding persisted item.
            SharedPreferences sp = ctx.getApplicationContext().getSharedPreferences(PREF, Context.MODE_PRIVATE);
            String previous = sp.getString(KEY_ITEMS, "[]");
            if (!sp.edit().putString(KEY_ITEMS, arr.toString()).commit()) {
                // commit() can update the in-memory map even when the disk write fails.
                sp.edit().putString(KEY_ITEMS, previous).commit();
                throw new IllegalStateException("无法保存提醒");
            }
        } catch (Exception e) {
            DiagLog.w("DaAiAI", "reminder persistence failed", e);
            throw new IllegalStateException("提醒保存失败，请检查存储空间", e);
        }
    }

    private static void sort(List<Item> items) {
        Collections.sort(items, new Comparator<Item>() {
            @Override public int compare(Item a, Item b) {
                return a.triggerAt < b.triggerAt ? -1 : (a.triggerAt > b.triggerAt ? 1 : 0);
            }
        });
    }

    public static synchronized Item schedule(Context ctx, long triggerAt, String message) {
        if (ctx == null) return null;
        long now = System.currentTimeMillis();
        if (triggerAt <= now || triggerAt - now > MAX_AHEAD_MS || Thread.currentThread().isInterrupted()) return null;
        long at = Math.max(now + MIN_AHEAD_MS, triggerAt);
        String msg = message == null ? "" : message.trim();
        if (msg.length() > 80) msg = msg.substring(0, 80);
        if (msg.isEmpty()) msg = "到时间了";
        List<Item> items = load(ctx);
        long id = Math.max(1L, System.currentTimeMillis());
        while (containsId(items, id)) id++;
        Item it = new Item();
        it.id = id;
        it.triggerAt = at;
        it.message = msg;
        items.add(it);
        sort(items);
        save(ctx, items);
        if (!scheduleAlarm(ctx, it)) {
            items.remove(it);
            save(ctx, items);
            return null;
        }
        DiagLog.i("DaAiAI", "reminder scheduled id=" + it.id + " at="
                + formatTime(it.triggerAt));
        return it;
    }

    private static boolean containsId(List<Item> items, long id) {
        for (Item it : items) if (it.id == id) return true;
        return false;
    }

    private static boolean scheduleAlarm(Context ctx, Item it) {
        try {
            AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
            PendingIntent pi = pendingIntent(ctx, it.id);
            if (am == null || pi == null) throw new IllegalStateException("AlarmManager unavailable");
            long trigger = Math.max(Math.max(it.triggerAt, it.retryAt), System.currentTimeMillis() + 200L);
            am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, trigger, pi);
            return true;
        } catch (Exception e) {
            DiagLog.w("DaAiAI", "exact alarm rejected id=" + it.id, e);
            return false;
        }
    }

    // Backstop for a slow provider or failed process. A cancelled id cannot be claimed again.
    static void rearm(Context ctx, long id) {
        Item next = new Item();
        next.id = id;
        next.retryAt = System.currentTimeMillis() + 30000L;
        if (!scheduleAlarm(ctx, next)) BridgeService.sLastError = "提醒重排失败";
    }

    private static PendingIntent pendingIntent(Context ctx, long id) {
        Intent i = new Intent(ctx.getApplicationContext(), ReminderReceiver.class);
        i.setAction(ACTION_FIRE);
        i.putExtra(EXTRA_ID, id);
        // Include the id in the intent identity as well as the request code.  This
        // avoids a rare collision after the request-code integer wraps.
        i.setData(Uri.parse("daai://reminder/" + id));
        int req = (int) (id & 0x7fffffffL);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        // Android 12+ requires an explicit mutability declaration.  The receiver
        // only reads its immutable id and never needs to modify the intent.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) flags |= PendingIntent.FLAG_IMMUTABLE;
        return PendingIntent.getBroadcast(ctx.getApplicationContext(), req, i,
                flags);
    }

    /** Reschedule persisted reminders after boot / app update / service start. */
    public static synchronized void rescheduleAll(Context ctx) {
        if (ctx == null) return;
        try {
            for (Item it : load(ctx)) {
                // A process exit during handoff leaves an inspectable, cancellable record.
                if (!it.automatic()) continue;
                if (!scheduleAlarm(ctx, it)) BridgeService.sLastError = "部分提醒重排失败，请检查闹钟服务";
            }
        } catch (Exception e) {
            DiagLog.w("DaAiAI", "reminder rearm failed", e);
            BridgeService.sLastError = "提醒列表读取失败";
        }
    }

    private static void disarm(Context ctx, long id) {
        try {
            AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
            if (am != null) am.cancel(pendingIntent(ctx, id));
        } catch (Exception e) {
            // A stray delivery cannot ring once the durable item is gone.
            DiagLog.w("DaAiAI", "alarm cancel failed id=" + id, e);
        }
    }

    static synchronized Item pending(Context ctx, long id) {
        for (Item item : load(ctx)) if (item.id == id) return item;
        return null;
    }

    static synchronized boolean claim(Context ctx, long id) {
        List<Item> items = load(ctx);
        for (Item it : items) {
            if (it.id != id || !it.due(System.currentTimeMillis())) continue;
            it.sending = true;
            save(ctx, items);
            return true;
        }
        return false;
    }

    static synchronized boolean claimed(Context ctx, long id) {
        Item it = pending(ctx, id);
        return it != null && it.sending;
    }

    // Busy microphone and contention do not spend the three handoff retries.
    static synchronized void defer(Context ctx, long id, boolean claimed, boolean rejected) {
        List<Item> items = load(ctx);
        for (Item it : items) {
            if (it.id != id || it.sending != claimed) continue;
            it.sending = false;
            if (rejected) {
                ++it.failures;
                it.retryAt = System.currentTimeMillis() + (30000L << (it.failures - 1));
                save(ctx, items);
            } else {
                if (!it.automatic()) return;
                it.retryAt = Math.max(it.retryAt, System.currentTimeMillis() + 30000L);
                save(ctx, items);
            }
            if (!it.automatic()) {
                disarm(ctx, id);
                BridgeService.sLastError = "提醒交接连续失败，请检查待办提醒";
            }
            else if (!scheduleAlarm(ctx, it)) BridgeService.sLastError = "提醒重排失败";
            return;
        }
    }

    public static synchronized Item take(Context ctx, long id) {
        if (ctx == null) return null;
        List<Item> items = load(ctx);
        Item found = null;
        for (int i = 0; i < items.size(); i++) {
            if (items.get(i).id == id) {
                found = items.remove(i);
                break;
            }
        }
        if (found != null) {
            save(ctx, items);
            disarm(ctx, id);
        }
        return found;
    }

    public static synchronized int cancelAll(Context ctx) {
        List<Item> items = load(ctx);
        if (items.isEmpty()) return 0;
        save(ctx, new ArrayList<>());
        for (Item it : items) disarm(ctx, it.id);
        return items.size();
    }

    public static synchronized int cancelById(Context ctx, long id) {
        return take(ctx, id) == null ? 0 : 1;
    }

    public static synchronized int cancelMatching(Context ctx, String query) {
        String q = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        if (q.isEmpty()) return 0;
        List<Item> keep = new ArrayList<>();
        List<Item> removed = new ArrayList<>();
        for (Item it : load(ctx)) {
            boolean match = (it.message != null && it.message.toLowerCase(Locale.ROOT).contains(q))
                    || String.valueOf(it.id).equals(q);
            (match ? removed : keep).add(it);
        }
        if (!removed.isEmpty()) {
            save(ctx, keep);
            for (Item it : removed) disarm(ctx, it.id);
        }
        return removed.size();
    }

    // ------------------------------------------------------------------ formatting helpers
    public static String formatTime(long millis) {
        try {
            return new SimpleDateFormat("M月d日 HH:mm", Locale.CHINA).format(new Date(millis));
        } catch (Throwable t) {
            return String.valueOf(millis);
        }
    }

    public static String formatClock(long millis) {
        try {
            return new SimpleDateFormat("HH:mm", Locale.CHINA).format(new Date(millis));
        } catch (Throwable t) {
            return "";
        }
    }

    public static String describeDelay(long triggerAt, long now) {
        long d = Math.max(0L, triggerAt - now);
        long sec = Math.max(1L, (d + 500L) / 1000L);
        if (sec < 60L) return sec + "秒后";
        if (sec < 3600L) {
            long m = sec / 60L;
            long s = sec % 60L;
            return s == 0L ? (m + "分钟后") : (m + "分" + s + "秒后");
        }
        long h = sec / 3600L;
        long m = (sec % 3600L) / 60L;
        return m == 0L ? (h + "小时后") : (h + "小时" + m + "分钟后");
    }

    public static String spokenConfirmation(Context ctx, Item it) {
        long now = System.currentTimeMillis();
        long delta = it.triggerAt - now;
        String when;
        if (delta <= 24L * 3600L * 1000L) {
            when = describeDelay(it.triggerAt, now) + "（" + formatClock(it.triggerAt) + "）";
        } else {
            when = formatTime(it.triggerAt);
        }
        return "好的，已设置提醒：" + when + "提醒你，" + it.message + "。";
    }

    // ------------------------------------------------------------------ natural language parsing
    private static final Pattern P_UNIT = Pattern.compile(
            "(\\d+(?:\\.\\d+)?|[零〇一二两三四五六七八九十百千]+)\\s*(?:个)?\\s*(周|星期|天|日|小时|钟头|分钟|分|秒钟|秒)");
    private static final Pattern P_CLOCK = Pattern.compile(
            "(今天|今晚|明天|明早|明晚|后天|(?:\\d{1,2}|[一二两三四五六七八九十]+)天后)?[，,]?\\s*(凌晨|早上|上午|中午|下午|傍晚|晚上|夜里)?\\s*" +
                    "(?<!\\d)(\\d{1,2}|[零〇一二两三四五六七八九十]+)\\s*(?:[点點时時]|[:：](?=\\s*\\d))\\s*" +
                    "(一刻|三刻|半|\\d{1,2}|[零〇一二两三四五六七八九十]+)?(?!\\d)\\s*分?");
    private static final Pattern TRIGGER = Pattern.compile(
            "叫醒|叫我|喊我|喊醒|提醒|闹钟|唤醒|通知我|计时|倒计时");
    private static final Pattern NO_CREATE = Pattern.compile(
            "取消|删除|清除|清空|关掉|关闭|不要|不用|别再|别叫|别提醒|停止|查看|查询|有哪些|都有|有没有|还有|几点|多久|怎么|如何|为什么|是什么|哪个|每天|每日|每周|每隔|工作日|改到|改成|改为");

    static boolean mentionsReminder(String s) {
        return s != null && TRIGGER.matcher(s).find();
    }

    /** One-shot commands only. Never turn a query, cancellation or recurrence into a new alarm. */
    public static Parsed parse(String raw) {
        return parseAt(raw, System.currentTimeMillis());
    }

    static Parsed parseAt(String raw, long now) {
        if (!mentionsReminder(raw)) return null;
        String text = NativeRules.stripLeadingWake(raw).trim();
        String intent = text.replaceAll("[\\s，,。！!]+", "");
        if (intent.matches(".*(?:[?？]|设好了吗|设了吗|叫我了吗|提醒我了吗|闹钟吗|提醒吗|闹钟还有多久|每天|每周|每日|每隔|工作日).*")
                || intent.matches(".*(?:闹钟|提醒|叫我|计时器)(?:我|给我|帮我|就)?(?:不要了?|不用了?|别|算了|取消|删除|清除|还有|设好了|改成|改到|改为).*")
                || intent.matches(".*(?:闹钟|提醒|计时器)(?:给我|帮我)?(?:关掉|关闭|停止)(?:了|吧)?$")
                || intent.matches(".*(?:别|不要|不用)(?:给我|帮我)?(?:定|订|设|叫醒|喊我|通知).*")
                || intent.matches(".*(?:不要了|不用了|算了|取消掉?|取消了|吗|么|还在不在|有没有|不需要了|不想要了)$")) return null;
        String norm = text.replace("：", ":").replace("點", "点").replaceAll("\\s+", "")
                .replace("半天", "12小时").replace("俩小时", "2小时")
                .replaceAll("([0-9一二两三四五六七八九十]+)个?半小时", "$1小时30分钟")
                .replace("半小时", "30分钟").replace("半个小时", "30分钟")
                .replace("半分钟", "30秒").replace("一刻钟", "15分钟");
        Matcher marker = TRIGGER.matcher(norm);
        if (!marker.find()) return null;
        String prefix = norm.substring(0, marker.start());
        if (NO_CREATE.matcher(prefix).find()) return null;
        String time = prefix.replaceFirst("^(?:请|麻烦|帮我|给我|帮忙|设定|设置|设|定|订|添加|一个(?!小时|钟头|星期|月)|个|在|过|再过|开始|来)+", "");
        time = time.replaceFirst("(?:帮我|给我)?(?:设定|设置|定|设)(?:一个|个)?$", "");
        if (time.isEmpty()) {
            // Verb first. Only split a body after a complete leading time.
            time = norm.substring(marker.end()).replaceFirst("^(?:我|一下|在|，|,)+", "");
            Matcher clock = P_CLOCK.matcher(time);
            if (clock.lookingAt()) {
                String rest = time.substring(clock.end());
                if (rest.matches("^(?:[:：点]|[0-9]|后|或|再过|到|和|改|不要|不用|取消|的闹钟吗).*")) return null;
                time = clock.group();
            } else {
                if (P_CLOCK.matcher(time).find()) return null;
                time = time.replaceFirst("((?:以|之)?后).*", "$1");
            }
        }
        time = time.replaceFirst("[，,。！!吧]+$", "").replaceFirst("的$", "");
        if (NO_CREATE.matcher(time).find()) return null;
        if (P_CLOCK.matcher(time).matches()) return parseAbsolute(time, text, now);
        return parseRelative(time.replaceFirst("(?:以|之)?后$", ""), text, now);
    }

    private static Parsed parseRelative(String norm, String original, long now) {
        Matcher m = P_UNIT.matcher(norm);
        double totalSec = 0;
        boolean found = false;
        int previousEnd = 0;
        while (m.find()) {
            if (m.start() != previousEnd) return null;
            previousEnd = m.end();
            double v = parseNumber(m.group(1), -1);
            if (v < 0) continue;
            String unit = m.group(2);
            double mult;
            if (unit.startsWith("周") || unit.startsWith("星期")) mult = 7 * 86400;
            else if (unit.equals("天") || unit.equals("日")) mult = 86400;
            else if (unit.startsWith("小时") || unit.equals("钟头")) mult = 3600;
            else if (unit.startsWith("分")) mult = 60;
            else mult = 1;
            totalSec += v * mult;
            found = true;
        }
        if (!found || previousEnd != norm.length() || totalSec < 1) return null;
        if (totalSec > 30.0 * 24 * 3600) return null;
        Parsed p = new Parsed();
        p.delaySeconds = (int) Math.max(1, Math.round(totalSec));
        p.triggerAt = now + p.delaySeconds * 1000L;
        p.message = extractMessage(original);
        p.relative = true;
        return p;
    }

    static Parsed parseClock(String time) {
        return time == null ? null : parseAbsolute(time, time, System.currentTimeMillis());
    }

    private static Parsed parseAbsolute(String norm, String original, long now) {
        Matcher m = P_CLOCK.matcher(norm);
        if (!m.matches()) return null;
        String dayWord = m.group(1) == null ? "" : m.group(1);
        String period = m.group(2) == null ? "" : m.group(2);
        int hour = (int) parseNumber(m.group(3), -1);
        if (hour < 0 || hour > 24) return null;
        String minRaw = m.group(4);
        int minute = 0;
        if (minRaw != null && !minRaw.isEmpty()) {
            if ("半".equals(minRaw)) minute = 30;
            else if ("一刻".equals(minRaw)) minute = 15;
            else if ("三刻".equals(minRaw)) minute = 45;
            else minute = (int) parseNumber(minRaw, -1);
        }
        if (minute < 0 || minute > 59) return null;
        boolean midnight = hour == 24 || (hour == 12 && (period.contains("晚上") || dayWord.contains("晚")));
        if (hour == 24 && minute != 0) return null;
        if (midnight) hour = 0;
        boolean pm = period.contains("下午") || period.contains("傍晚") || period.contains("晚上") || period.contains("夜里")
                || dayWord.contains("晚");
        boolean am = period.contains("凌晨") || period.contains("早上") || period.contains("上午");
        if (pm && !midnight && hour < 12) hour += 12;
        if (period.contains("中午") && hour < 11) hour += 12;
        if (am && hour == 12) hour = 0;
        if (hour < 0 || hour > 23) return null;

        Calendar cal = Calendar.getInstance();
        cal.setTimeInMillis(now);
        cal.set(Calendar.SECOND, 0);
        cal.set(Calendar.MILLISECOND, 0);
        cal.set(Calendar.HOUR_OF_DAY, hour);
        cal.set(Calendar.MINUTE, minute);
        if (midnight) cal.add(Calendar.DAY_OF_YEAR, 1);
        if (dayWord.contains("明天") || dayWord.contains("明早") || dayWord.contains("明晚")) {
            cal.add(Calendar.DAY_OF_YEAR, 1);
        } else if (dayWord.contains("后天")) {
            cal.add(Calendar.DAY_OF_YEAR, 2);
        } else if (dayWord.endsWith("天后")) {
            int days = cnToInt(dayWord.substring(0, dayWord.length() - 2));
            if (days < 1 || days > 30) return null;
            cal.add(Calendar.DAY_OF_YEAR, days);
        } else if (cal.getTimeInMillis() <= now) {
            if (!dayWord.isEmpty()) return null; // explicit "today" has already passed
            cal.add(Calendar.DAY_OF_YEAR, 1);
        }
        Parsed p = new Parsed();
        p.triggerAt = cal.getTimeInMillis();
        if (p.triggerAt <= now || p.triggerAt - now > MAX_AHEAD_MS) return null;
        p.message = extractMessage(original);
        p.relative = false;
        p.delaySeconds = (int) Math.max(1, Math.ceil((p.triggerAt - now) / 1000.0));
        return p;
    }

    private static String extractMessage(String original) {
        if (original == null) return "到时间了";
        String s = original.trim();
        String[] markers = {"提醒我", "提醒一下我", "提醒", "叫醒我", "叫醒", "叫我", "喊我", "唤醒我", "通知我", "闹钟"};
        String rest = "";
        int markerPos = -1;
        String markerHit = "";
        for (String mk : markers) {
            int idx = s.lastIndexOf(mk);
            if (idx >= 0 && idx + mk.length() > markerPos) {
                markerPos = idx + mk.length();
                markerHit = mk;
            }
        }
        if (markerPos >= 0) rest = s.substring(markerPos);
        // Only strip a time when it followed the verb. Keep message content such
        // as “饭后吃药” or “下午3点开会” intact.
        if (markerPos > 0) {
            String before = s.substring(0, markerPos);
            if (!P_CLOCK.matcher(before).find() && !P_UNIT.matcher(before).find()
                    && !before.matches(".*(半个?小时|半分钟|一刻钟).*")) {
                if (!P_CLOCK.matcher(rest).lookingAt()) rest = rest.replaceFirst("^.*?(?:秒钟?|分钟?|小时|天|周|刻钟)(?:以|之)?后", "");
                rest = P_CLOCK.matcher(rest).replaceFirst("");
            }
        }
        rest = rest.replaceAll("^[，,。.、!！?？\\s]+", "");
        rest = rest.replaceAll("^(一下|我|你)", "");
        rest = rest.replaceAll("[。.!！?？\\s]+$", "");
        rest = rest.replaceAll("^(一下|吧|呗|啊|呀|哦|呢|哈)+$", "");
        rest = rest.replaceAll("(吧|呗|啊|呀|哦|呢|哈)$", "");
        if (rest.length() > 60) rest = rest.substring(0, 60);
        if (!rest.isEmpty() && !rest.equals("闹钟")) return rest;
        if (markerHit.contains("叫") || markerHit.contains("喊") || markerHit.contains("唤醒")
                || original.contains("叫醒") || original.contains("叫我")) {
            return "该起床了";
        }
        return "到时间了";
    }

    private static double parseNumber(String s, double fallback) {
        if (s == null) return fallback;
        String t = s.trim();
        if (t.isEmpty()) return fallback;
        try {
            if (t.matches("\\d+(?:\\.\\d+)?")) return Double.parseDouble(t);
        } catch (Throwable ignored) {}
        int iv = cnToInt(t);
        return iv < 0 ? fallback : iv;
    }

    public static int cnToInt(String s) {
        if (s == null) return -1;
        String t = s.trim();
        if (t.isEmpty()) return -1;
        if (t.matches("\\d+")) {
            try { return Integer.parseInt(t); } catch (Throwable ignored) { return -1; }
        }
        int total = 0, section = 0, number = 0;
        boolean any = false;
        for (int i = 0; i < t.length(); i++) {
            char c = t.charAt(i);
            int d;
            switch (c) {
                case '零': case '〇': d = 0; break;
                case '一': d = 1; break;
                case '二': case '两': d = 2; break;
                case '三': d = 3; break;
                case '四': d = 4; break;
                case '五': d = 5; break;
                case '六': d = 6; break;
                case '七': d = 7; break;
                case '八': d = 8; break;
                case '九': d = 9; break;
                case '十': {
                    any = true;
                    if (number == 0) number = 1;
                    section += number * 10;
                    number = 0;
                    continue;
                }
                case '百': {
                    any = true;
                    if (number == 0) number = 1;
                    section += number * 100;
                    number = 0;
                    continue;
                }
                case '千': {
                    any = true;
                    if (number == 0) number = 1;
                    section += number * 1000;
                    number = 0;
                    continue;
                }
                default: return -1;
            }
            any = true;
            number = d;
        }
        if (!any) return -1;
        return total + section + number;
    }
}
