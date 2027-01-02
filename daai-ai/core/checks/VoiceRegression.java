package com.lx04.ai;

import com.lx04.ai.TurnTrace.End;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Host-side checks. Run with the compiled core classes and the SDK android.jar. */
public final class VoiceRegression {
    private static void require(boolean ok, String detail) {
        if (!ok) throw new AssertionError(detail);
    }

    private static void delay(String text, int seconds) {
        Reminders.Parsed p = Reminders.parse(text);
        require(p != null && p.relative && p.delaySeconds == seconds,
                text + " -> " + (p == null ? null : p.delaySeconds));
    }

    private static String repeat(char c, int length) {
        char[] chars = new char[length];
        Arrays.fill(chars, c);
        return new String(chars);
    }

    private static void sessionCommands() {
        for (String stop : new String[]{"停止播报", "停止回答", "别说了", "不用说了", "不要再说了",
                "退出对话", "结束对话", "不聊了", "停止", "退出", "退下", "停止对话"}) {
            require(SessionCommands.match(stop, false, false, false) == SessionCommands.STOP, stop);
            require(SessionCommands.match("小爱同学，" + stop + "！", false, true, true) == SessionCommands.STOP, stop);
            require(SessionCommands.match("不要" + stop, true, false, false) == SessionCommands.NONE, "negation " + stop);
            require(SessionCommands.match("“" + stop + "”", true, false, false) == SessionCommands.NONE, "quote " + stop);
        }
        for (String phrase : new String[]{"换个话题", "换一个话题", "换个新话题", "重新开始", "重新开始对话"}) {
            SessionCommands command = SessionCommands.match(" " + phrase + "。", true, false, false);
            boolean restart = phrase.startsWith("重新");
            require(command == (restart ? SessionCommands.RESTART : SessionCommands.TOPIC), phrase);
            require(command.confirmation.equals(restart ? "好，重新开始。" : "好，我们换个话题。"), "confirmation");
            require(SessionCommands.match(phrase, false, false, false) == SessionCommands.NONE, "first " + phrase);
            require(SessionCommands.match(phrase, true, true, false) == SessionCommands.NONE, "busy " + phrase);
            require(SessionCommands.match(phrase, true, false, true) == SessionCommands.NONE, "speaking " + phrase);
            require(SessionCommands.match("不要" + phrase, true, false, false) == SessionCommands.NONE, phrase);
        }
        for (String phrase : new String[]{null, "", "他说重新开始是什么意思", "不要换个话题", "退出当前应用",
                "换个话题吧", "「重新开始」", "\"换个话题\"", "别退下", "不要停止对话", "停止播放音乐", "小爱同学‘退出’"}) {
            require(SessionCommands.match(phrase, true, false, false) == SessionCommands.NONE, "literal " + phrase);
        }
    }

    private static void spokenText() {
        String exact = repeat('问', 1798) + "😀";
        require(SpokenText.fit(exact).equals(exact), "1800 unchanged");
        require(SpokenText.fit("  你好！\n").equals("  你好！\n"), "short unchanged");
        require(SpokenText.fit(exact + "尾").equals(repeat('问', 1798) + "…"), "no split emoji");
        require(SpokenText.fit("😀😀😀", 5).equals("😀😀…"), "keep both emoji");
        for (char boundary : "。！？!?；;\n".toCharArray()) {
            String lead = "一。第二句" + boundary;
            require(SpokenText.fit(lead + "不完整的尾巴", 9).equals(lead + "…"), "last boundary " + boundary);
        }
        require(SpokenText.fit("价格3.1415926", 7).equals("价格3.14…"), "decimal");
        require(SpokenText.fit("完整。" + repeat('尾', 2200)).equals("完整。…"), "default semantic limit");
    }

    private static void addPair(List<ChatLog.Msg> list, String user, String reply) {
        list.add(new ChatLog.Msg("user", user));
        list.add(new ChatLog.Msg("assistant", reply));
    }

    private static void checkHistory(ChatLog.History history, int turns) {
        require(history.messages.size() == turns * 2, "history turns " + turns);
        require(history.bytes <= ChatLog.MAX_BYTES && history.bytes == (turns == 0 ? 0
                : history.json.getBytes(StandardCharsets.UTF_8).length), "exact JSON budget");
        for (int i = 0; i < history.messages.size(); i++) {
            ChatLog.Msg msg = history.messages.get(i);
            require(msg.role.equals(i % 2 == 0 ? "user" : "assistant"), "adjacent roles");
            require(msg.text.length() <= 8000 && !Character.isHighSurrogate(msg.text.charAt(msg.text.length() - 1)),
                    "safe text limit");
        }
    }

    private static void history() {
        require(ChatLog.MAX_BYTES == 65536, "64 KiB");
        checkHistory(ChatLog.fit(null), 0);
        checkHistory(ChatLog.decode(""), 0);
        checkHistory(ChatLog.decode(repeat('x', 300000)), 0);
        List<ChatLog.Msg> list = new ArrayList<>();
        for (int i = 0; i < 10; i++) addPair(list, "q" + i, "a" + i);
        ChatLog.History h = ChatLog.fit(list);
        checkHistory(h, 6);
        require(h.messages.get(0).text.equals("q4") && h.messages.get(11).text.equals("a9"), "newest six");
        list.clear();
        list.add(new ChatLog.Msg("assistant", "orphan"));
        list.add(new ChatLog.Msg("user", "broken"));
        list.add(null);
        list.add(new ChatLog.Msg("assistant", "wrong turn"));
        addPair(list, " ", "empty user");
        addPair(list, "valid", "pair");
        list.add(new ChatLog.Msg("user", "unfinished"));
        h = ChatLog.fit(list);
        checkHistory(h, 1);
        require("valid".equals(h.messages.get(0).text), "recover intact adjacent turns");
        list.clear();
        String longText = repeat('字', 7999) + "😀尾";
        addPair(list, longText, longText);
        h = ChatLog.fit(list);
        checkHistory(h, 1);
        require(h.messages.get(0).text.length() == 7999 && h.messages.get(1).text.length() == 7999, "8000 bound");
        addPair(list, repeat('新', 8000), repeat('答', 8000));
        h = ChatLog.fit(list);
        checkHistory(h, 1);
        require(h.messages.get(0).text.startsWith("新"), "evict whole oldest UTF-8 pair");
        list.clear();
        addPair(list, "x" + repeat('\u0001', 7999), "y" + repeat('\u0002', 7999));
        checkHistory(ChatLog.fit(list), 0);
        list.clear();
        for (int i = 0; i < 4; i++) addPair(list, repeat('"', 4000), repeat('\\', 4000));
        int remaining = ChatLog.MAX_BYTES - ChatLog.fit(list).bytes;
        require(remaining > 0 && remaining < 4000, "escape accounting");
        list.set(7, new ChatLog.Msg("assistant", repeat('\\', 4000) + repeat('a', remaining)));
        h = ChatLog.fit(list);
        checkHistory(h, 4);
        require(h.bytes == ChatLog.MAX_BYTES, "exact 64 KiB accepted");
        list.set(7, new ChatLog.Msg("assistant", list.get(7).text + "x"));
        checkHistory(ChatLog.fit(list), 3);
    }

    // With a host org.json jar before android.jar, pass --json to exercise the Android parser API too.
    private static void jsonRecovery() throws Exception {
        List<ChatLog.Msg> list = new ArrayList<>();
        String text = "换行\n引号\"反斜线\\控制\u0001😀";
        addPair(list, text, "回复");
        String json = ChatLog.fit(list).json;
        ChatLog.History h = ChatLog.decode(json);
        checkHistory(h, 1);
        require(h.messages.get(0).text.equals(text), "JSON round trip");
        checkHistory(ChatLog.decode(json + "garbage"), 0);
        checkHistory(ChatLog.decode("[{"), 0);
        checkHistory(ChatLog.decode("[{\"role\":\"user\",\"text\":12},{\"role\":\"assistant\",\"text\":\"a\"}]"), 0);
        checkHistory(ChatLog.decode("[null,{},42," + json.substring(1)), 1);
        list.clear();
        addPair(list, repeat('中', 8000), repeat('文', 8000));
        String body = ChatLog.fit(list).json;
        checkHistory(ChatLog.decode(body.substring(0, body.length() - 1) + "," + body.substring(1)), 1);
        org.json.JSONObject args = new org.json.JSONObject();
        require(McpClient.allowed("pc_get_system_info", args), "status allowed");
        require(!McpClient.allowed("pc_write_file", args) && !McpClient.allowed("pc_new", args), "deny by default");
        require(!McpClient.allowed("pc_get_system_info", args.put("command", "test")), "no remote parameters");
        String marker = Long.toHexString(System.nanoTime());
        require(marker.equals(AiClientLite.headersGemini(marker).getString("x-goog-api-key")), "header");
        org.json.JSONObject info = new org.json.JSONObject().put("os", "Windows 11").put("cpu_count", 4)
                .put("irrelevant", "private-text");
        String summary = McpClient.statusSummary(new org.json.JSONObject().put("structuredContent", info));
        require(summary.contains("Windows 11") && summary.contains("4") && !summary.contains("private-text"), "only status fields");
        byte[] stream = "data: {\"id\":1,\"jsonrpc\":\"2.0\",\"result\":{}}\n\n".getBytes("UTF-8");
        require(McpClient.readEvents(new java.io.ByteArrayInputStream(stream), 1, stream.length).has("result"), "sse bounded");
        try {
            McpClient.readEvents(new java.io.ByteArrayInputStream(stream), 1, stream.length - 5);
            throw new AssertionError("event over limit");
        } catch (java.io.IOException expected) {}
        System.out.println("ChatLog JSON recovery passed");
    }

    private static void commits() {
        TurnCommit pending = new TurnCommit();
        long generation = ChatLog.generation();
        String spoken = SpokenText.fit("先说完这句。" + repeat('字', 1900));
        for (End end : new End[]{End.NATIVE_FINISH, End.TIMER}) {
            pending.sent(generation, "问题", spoken, true, true);
            require(pending.finish(end, false) == null, "send without play " + end);
            pending.sent(generation, "问题", spoken, true, true);
            TurnCommit.Pair pair = pending.finish(end, true);
            require(pair != null && pair.reply.equals(spoken) && pair.user.equals("问题")
                    && pair.generation == generation, "one spoken pair " + end);
            require(pending.finish(end, true) == null, "consumed once");
        }
        for (End end : End.values()) {
            if (end == End.NATIVE_FINISH || end == End.TIMER) continue;
            pending.sent(generation, "问题", spoken, true, true);
            require(pending.finish(end, true) == null, "cancelled " + end);
        }
        pending.sent(generation, "", "好，重新开始。", true, true);
        require(pending.finish(End.NATIVE_FINISH, true) == null, "local confirmation");
        pending.sent(generation, "问题", "失败提示", false, true);
        require(pending.finish(End.NATIVE_FINISH, true) == null, "model failed");
        pending.sent(generation, "问题", spoken, true, false);
        require(pending.finish(End.TIMER, true) == null, "send failed");
        pending.sent(generation, "问题", spoken, true, true);
        pending.cancel();
        require(pending.finish(End.NATIVE_FINISH, true) == null, "wake then late finish");
        pending.sent(generation, "问题", spoken, true, true);
        ChatLog.clear(null);
        TurnCommit.Pair stale = pending.finish(End.TIMER, true);
        require(ChatLog.generation() != generation && !ChatLog.commitTurn(null, stale.generation, stale.user, stale.reply),
                "concurrent clear rejects in-flight pair before storage");
    }

    private static void traces() {
        TurnTrace trace = new TurnTrace();
        require(trace.last() == null && trace.lastSummary().equals("暂无记录"), "empty trace");
        trace.begin(1, 100, SessionCommands.NONE);
        trace.model(1300, true, 2);
        trace.sent(1450);
        trace.started(1700);
        TurnTrace.Entry done = trace.finish(End.NATIVE_FINISH, 4100, true, true);
        require(done.ok && done.committed && done.tools == 2 && done.modelMs == 1200 && done.sentMs == 1350
                && done.startMs == 1600 && done.finishMs == 4000 && done.totalMs == 4000, "stage offsets");
        require(trace.lastSummary().equals("模型 1.2s · 播报 2.4s · 总 4.0s · 已完成"), "native summary");
        require(trace.finish(End.CANCEL, 4200, false, false) == null && trace.size() == 1, "no duplicate trace");
        trace.begin(2, 0, SessionCommands.NONE);
        trace.model(400, true, 0);
        trace.sent(500);
        TurnTrace.Entry timeout = trace.finish(End.TIMER, 9000, false, false);
        require(!timeout.ok && timeout.summary.contains("未确认开播") && timeout.finishMs == -1, "unplayed timeout");
        trace.begin(3, 0, SessionCommands.NONE);
        trace.model(400, true, 0);
        trace.sent(500);
        trace.started(700);
        TurnTrace.Entry timer = trace.finish(End.TIMER, 9000, true, true);
        require(timer.ok && timer.committed && timer.finishMs == -1 && timer.summary.contains("计时收尾")
                && !timer.summary.contains("已完成"), "degraded completion");
        trace.begin(4, 0, SessionCommands.NONE);
        trace.model(400, false, 0);
        trace.sent(500);
        trace.started(700);
        TurnTrace.Entry failed = trace.finish(End.NATIVE_FINISH, 1300, true, false);
        require(!failed.ok && failed.reason.equals("model-failed") && failed.summary.contains("模型失败"), "model failure");
        trace.begin(5, 0, SessionCommands.TOPIC);
        trace.sent(500);
        trace.started(700);
        TurnTrace.Entry local = trace.finish(End.NATIVE_FINISH, 1500, true, false);
        require(local.ok && !local.committed && local.reason.equals("change-topic")
                && !local.summary.contains("模型") && !local.diagnostic().contains(SessionCommands.TOPIC.confirmation),
                "local confirmation metadata only");
        trace.begin(6, 0, SessionCommands.NONE);
        trace.model(350, true, 0);
        require(trace.finish(End.SEND_FAILED, 600, false, false).summary.contains("播报发送失败"), "send failure");
        trace.begin(7, 0, SessionCommands.STOP);
        TurnTrace.Entry stopped = trace.finish(End.CANCEL, 10, false, false);
        require(!stopped.ok && stopped.summary.contains("已结束连续对话") && stopped.modelMs == -1, "end listening");
        for (int i = 8; i <= 40; i++) {
            trace.begin(i, 100, SessionCommands.NONE);
            TurnTrace.Entry cancelled = trace.finish(End.WAKE, 300, false, false);
            require(!cancelled.ok && cancelled.summary.contains("已取消") && cancelled.reason.equals("wake"), "wake");
        }
        require(trace.size() == 12 && trace.last().seq == 40, "trace ring");
        trace.begin(41, 100, SessionCommands.NONE);
        TurnTrace.Entry dismissed = trace.finish(End.DISMISS, 500, false, false);
        require(!dismissed.ok && dismissed.reason.equals("overlay-dismissed")
                && dismissed.summary.contains("已取消"), "overlay dismiss");
        for (java.lang.reflect.Method m : TurnTrace.class.getDeclaredMethods()) {
            for (Class<?> type : m.getParameterTypes()) require(type != String.class, "no raw trace input " + m);
        }
    }

    public static void main(String[] args) throws Exception {
        Reminders.Item item = new Reminders.Item();
        require(item.automatic(), "pending alarm");
        item.triggerAt = 10;
        item.retryAt = 20;
        require(!item.due(15) && item.due(20), "honor both due times");
        item.sending = true;
        require(!item.automatic(), "ambiguous handoff must not replay");
        item.sending = false;
        item.failures = 4;
        require(!item.automatic(), "bounded retries");
        for (int max = 1; max <= 100; max++) {
            for (int stream = 0; stream <= 5; stream++) {
                int cap = SafeAudio.ceiling(stream, max);
                require(cap < max && cap * 100 <= max * SafeAudio.capPercentFor(stream), "safe ceiling");
            }
        }
        require(AiClientLite.computerStatus("看看我的电脑状态"), "explicit PC status");
        require(!AiClientLite.computerStatus("不要查看电脑状态") && !AiClientLite.computerStatus("查看电脑状态然后写入文件"), "PC scope");
        require(McpClient.normalizeUrl("example.test/mcp").startsWith("https://"), "default TLS");
        require(!McpClient.secureTransport("http://example.test", Long.toString(System.nanoTime())), "no cleartext bearer");
        require(AiClientLite.normalizeBase("openai", "172.100.0.1").startsWith("https://"), "numeric default TLS");
        for (String bad : new String[]{"http://example.test", "https://example.test/?q=1", "https://example.test/#part"}) {
            try { AiClientLite.normalizeBase("gemini", bad); throw new AssertionError("unsafe endpoint"); }
            catch (IllegalArgumentException expected) {}
        }
        Calendar fixed = Calendar.getInstance();
        fixed.clear();
        fixed.set(2026, Calendar.DECEMBER, 30, 6, 0);
        long now = fixed.getTimeInMillis();
        fixed.set(2027, Calendar.JANUARY, 1, 8, 0);
        require(Reminders.parseAt("2天后上午8点提醒我喝水", now).triggerAt == fixed.getTimeInMillis(), "next year");
        fixed.set(2026, Calendar.DECEMBER, 31, 7, 0);
        require(Reminders.parseAt("明天，早上七点叫我", now).triggerAt == fixed.getTimeInMillis(), "day punctuation");
        for (String bad : new String[]{"明天7点的闹钟不要了", "明天7点的闹钟不用了", "明年1月3日7点叫我",
                "2小时后7点提醒我", "7点和8点叫我", "明天7点提醒我吗？", "7点闹钟取消了"})
            require(Reminders.parseAt(bad, now) == null, bad);
        for (String bad : new String[]{"不要关闭连续对话", "别关闭连续对话", "不要开启连续对话", "请问连续对话？", "“打开连续对话”"})
            require(!AsrSemantic.wantsContinuousOff(bad) && !AsrSemantic.wantsContinuousOn(bad), bad);
        require(AsrSemantic.wantsContinuousOff("不要连续对话") && AsrSemantic.wantsContinuousOn("开启连续对话"), "direction");
        Cfg initial = new Cfg();
        require(initial.apiKey.isEmpty() && initial.model.isEmpty() && !initial.mcpEnabled, "unconfigured defaults");
        Cfg switched = new Cfg();
        switched.baseUrl = "example.test";
        switched.bindTo(initial);
        require(!switched.historyScope.equals(initial.historyScope), "service change isolates history");
        String marker = Long.toHexString(System.nanoTime());
        initial.apiKey = switched.apiKey = marker;
        initial.mcpToken = switched.mcpToken = marker;
        switched.mcpUrl = "other.example.test/mcp";
        switched.bindTo(initial);
        require(switched.apiKey.isEmpty() && switched.mcpToken.isEmpty(), "no inherited credentials");
        initial.apiKey = initial.mcpToken = "";
        initial.baseUrl = "https://example.test/v1/";
        switched.bindTo(initial);
        require(switched.historyScope.equals(initial.historyScope), "equivalent base");
        String enabled = ScreenSchedule.buildStockJson("", true, 420, 1380, 600);
        String disabled = ScreenSchedule.buildStockJson(enabled, false, 420, 1380, 600);
        require(ScreenSchedule.needsStockSync(enabled, false, 420, 1380, 600)
                && !ScreenSchedule.needsStockSync(disabled, false, 420, 1380, 600), "disable schedule readback");
        try {
            McpClient.readAll(new java.io.ByteArrayInputStream(new byte[McpClient.STATUS_BYTES + 1]), McpClient.STATUS_BYTES);
            throw new AssertionError("oversize response");
        } catch (java.io.IOException expected) {}
        ToolBudget budget = new ToolBudget(10000L);
        java.util.function.Supplier<AiTools.Outcome> call = () -> new AiTools.Outcome(true, "done");
        require(budget.call("1", "device_status", "", call).ok, "initial call");
        require(budget.call("1", "device_status", "", call).ok && budget.executions == 1, "reused id");
        require(!budget.call("1", "device_status", "different", call).ok, "conflicting id");
        require(!budget.call("", "set_volume", "", call).ok, "unidentified write");
        for (int i = 2; i <= 5; i++) require(budget.call("" + i, "device_status", "", call).ok, "independent id");
        require(!budget.call("6", "device_status", "", call).ok && budget.executions == 5, "execution ceiling");
        require(!new ToolBudget(0).call("1", "device_status", "", call).ok, "deadline");
        require(!new ToolBudget(10000).call("1", "device_status", "",
                () -> new AiTools.Outcome(true, repeat('中', 6000))).ok, "byte ceiling");
        AiClientLite.Result rejected = AiClientLite.direct(new AiClientLite.Result(), new AiTools.Outcome(false, "设置提醒失败"));
        require(!rejected.ok && !rejected.remember && rejected.text.contains("失败"), "failed but speakable");
        require(!AiClientLite.localFailure("set_reminder", "失败").ok, "local failure");
        require(!AiClientLite.incomplete(new AiClientLite.Result()).remember, "no tool payload fallback");
        ReminderReceiver.Dispatch dispatch = new ReminderReceiver.Dispatch();
        require(!dispatch.close(), "not dispatched");
        try {
            dispatch.run();
            throw new AssertionError("late dispatch");
        } catch (java.util.concurrent.CancellationException expected) {}
        dispatch = new ReminderReceiver.Dispatch();
        dispatch.run();
        require(dispatch.close(), "ambiguous after dispatch");
        sessionCommands();
        spokenText();
        history();
        if (args.length > 0 && "--json".equals(args[0])) jsonRecovery();
        commits();
        traces();
        for (String pkg : new String[]{"com.lx04.mic", "com.lx04.ai", "com.lx04.ai.settings",
                "com.android.settings", "com.android.systemui", "com.xiaomi.mico.speech"}) {
            require(!IdleGuard.isStoppablePkg(pkg) && !IdleGuard.isCleanupTarget(pkg), "protected " + pkg);
            require(IdleGuard.anrRecoverCommand(pkg).equals("echo ANR_SKIPPED=1"), "ANR " + pkg);
        }
        IdleGuard.Snapshot page = IdleGuard.parse("mWakefulness=Awake\nmCurrentFocus=Window{u0 "
                + "com.lx04.ai.settings/.MainActivity}", 100000);
        require(page.isSuitePage() && page.awake, "settings must stay visible");
        IdleGuard.Snapshot idle = IdleGuard.parse("mWakefulness=Awake\nmLastUserActivityTime=110\n"
                + "mCurrentFocus=Window{u0 com.example.video/.MainActivity}", 100000);
        String clean = IdleGuard.cleanupCommand(false, "", java.util.Arrays.asList("com.example.video", "com.example.other"), idle);
        require(clean.contains("still_idle") && clean.contains("mLastUserActivityTime=110")
                && !clean.contains("'com.example.video'") && clean.contains("'com.example.other'"), "protect foreground");
        require(IdleGuard.isCleanupTarget("com.example.video"), "ordinary cleanup retained");
        delay("1分钟后叫我", 60);
        delay("一个小时后提醒我", 3600);
        delay("一小时后设置闹钟", 3600);
        require(Reminders.parse("明天七点的闹钟别响了") == null, "trailing refusal");
        require(Reminders.parse("提醒我两小时后七点喝水") == null, "ambiguous verb first");
        delay("过十秒叫我", 10);
        delay("定个一分钟闹钟", 60);
        delay("1小时30分钟后提醒我喝水", 5400);
        delay("一个半小时后提醒我", 5400);
        delay("两个半小时后叫醒我", 9000);
        delay("半分钟后叫我", 30);
        delay("1分钟后提醒我运动30分钟", 60);
        delay("一刻钟后提醒我", 900);
        delay("半个小时后提醒我喝水", 1800);
        for (String invalid : new String[]{"取消明天7点闹钟", "把明天7点的闹钟取消", "别叫我，1分钟后", "每天7点叫我",
                "查看明天7点的闹钟", "25:30叫我", "7点60分叫我", "31天后叫醒我", "0秒后提醒我",
                "五分钟的歌叫什么", "我还有一个小时的闹钟吗"}) {
            require(Reminders.parse(invalid) == null, invalid);
        }
        Reminders.Parsed p = Reminders.parse("明天早上七点一刻提醒我吃药");
        Calendar expected = Calendar.getInstance();
        expected.add(Calendar.DAY_OF_YEAR, 1);
        expected.set(Calendar.HOUR_OF_DAY, 7);
        expected.set(Calendar.MINUTE, 15);
        expected.set(Calendar.SECOND, 0);
        expected.set(Calendar.MILLISECOND, 0);
        require(p != null && p.triggerAt == expected.getTimeInMillis() && "吃药".equals(p.message),
                "absolute time and message");

        require("关闭电视".equals(Reminders.parse("一分钟后提醒我关闭电视").message), "action as message");
        require("饭后吃药".equals(Reminders.parse("半小时后提醒我饭后吃药").message), "message suffix");
        require(Reminders.parseClock("明天7点") != null && Reminders.parseClock("1分钟后") == null, "cancel by clock");
        require("你好".equals(AsrParser.parseTtsRequestContent("[SpeechManager]: ttsRequest.content=你好")), "TTS request");
        require("你好".equals(AsrParser.parseFinal("D/MICO.cap( 123): [TtsCard]: onAsrResult=你好")), "ASR");
        require(AsrParser.parseFinal("[Other]:onAsrResult=旧文本") == null, "wrong ASR source");
        require(!AsrParser.fromMico("D/MICO.cap( 123): x", "456"), "previous process");
        AsrParser.Cursor cursor = new AsrParser.Cursor();
        String event = "1798639200.100   123  88 D MICO.cap: [TtsCard]: onAsrResult=你好";
        require(!cursor.accept(event, "", 0) && !cursor.accept(event, "456", 0), "current pid required");
        require(cursor.accept(event, "123", 0) && !cursor.accept(event, "123", 0), "replay");
        require(cursor.accept(event.replace(".100", ".200"), "123", 0), "same words again");
        require(!cursor.accept(event.replace(".100", ".300"), "123", 1798639200400L), "stale tail");
        require(cursor.accept(event.replace("123", "456").replace(".100", ".500"), "456", 0), "new pid");
        require(!AsrParser.matchesReply("好", "好的，设置好了"), "short prefix");
        require(!AsrParser.isThinkingPlaceholder("深度思考中还发生了什么"), "real answer");
        require(AsrParser.isThinkingPlaceholder(ThinkingOverlay.PLACEHOLDER), "placeholder exact");
        require(AsrParser.isFollowupDismissLine("[WakeupView]:dismiss")
                && AsrParser.isOverlayDismissLine("[WakeupView]:dismiss")
                && !AsrParser.isOverlayDismissLine("[TtsCard]: onWakeupCancel"), "overlay dismiss parser");
        require(ThinkingOverlay.FIRST_DELAY_MS + 1000L < 8000L
                && ThinkingOverlay.REFRESH_MS + 1000L < 8000L, "placeholder margin before 8s auto-dismiss");
        require(ThinkingOverlay.FIRST_DELAY_MS
                        + (ThinkingOverlay.MAX_POSTS - 1L) * ThinkingOverlay.REFRESH_MS >= 180000L + 15000L,
                "placeholder coverage covers max model deadline");
        require(ThinkingOverlay.shouldPost(true, true, false, false, false, 0)
                && !ThinkingOverlay.shouldPost(false, true, false, false, false, 0)
                && !ThinkingOverlay.shouldPost(true, true, true, false, false, 0)
                && !ThinkingOverlay.shouldPost(true, true, false, true, false, 0)
                && !ThinkingOverlay.shouldPost(true, true, false, false, true, 0)
                && !ThinkingOverlay.shouldPost(true, true, false, false, false, ThinkingOverlay.MAX_POSTS),
                "placeholder scheduling guards");
        require(ThinkingOverlay.suppressionPollMs(1000, 0) == 0L
                && ThinkingOverlay.suppressionPollMs(1000, 4000) == ThinkingOverlay.SUPPRESS_POLL_MS
                && ThinkingOverlay.suppressionPollMs(1000, 1500) == 500L, "suppression polling");
        ReplyPlayback player = new ReplyPlayback();
        require(!player.started(), "initially idle");
        player.begin("第一轮", 100);
        require(player.request("第一轮。", 110) && !player.started() && player.start(150) && player.started(), "first round");
        player.begin("第二轮", 500);
        require(!player.started() && !player.finish(1200), "old finish");
        require(!player.request("第二轮", 490), "queued request");
        require(!player.request("深度思考中......", 600) && !player.start(700), "placeholder");
        require(!player.request("第一轮", 800) && !player.start(900), "late request");
        require(player.request("第二轮！", 1000) && !player.finish(1500), "finish before start");
        require(player.start(1600) && !player.start(1650), "duplicate start");
        require(!player.finish(1650) && player.started() && player.finish(2100)
                && !player.started() && !player.finish(2200), "one finish");
        player.begin("回复", 2400);
        require(player.request("回复", 2500) && player.start(2600), "new reply");
        require(!player.request(ThinkingOverlay.PLACEHOLDER, 2700) && player.started(),
                "late placeholder preserves final playback");
        require(!player.request("时间到了，该起床了", 2800) && !player.started() && !player.finish(3500), "alarm");
        require(VideoBridge.videoQueryFrom("看看今天天气") == null, "weather routing");
        require(VideoBridge.videoQueryFrom("看看我的电脑状态") == null, "PC routing");
        require(VideoBridge.videoQueryFrom("播放周杰伦的晴天") == null, "music routing");
        require("小猪佩奇".equals(VideoBridge.videoQueryFrom("播放小猪佩奇")), "video routing");
        require(!WebSearchTool.isUsableResult("没有搜索到相关结果"), "search failure");
        require(WebSearchTool.isUsableResult("联网搜索\n1. 标题"), "search results");

        CountDownLatch cancelled = new CountDownLatch(1);
        try {
            TimedWork.run(250, () -> {
                try { Thread.sleep(10000); }
                finally { cancelled.countDown(); }
                return true;
            });
            throw new AssertionError("timeout missing");
        } catch (java.net.SocketTimeoutException expectedTimeout) {
            require(cancelled.await(2, TimeUnit.SECONDS), "worker cancellation");
        }
        System.out.println("VoiceRegression passed");
    }
}
