package com.lx04.ai;

import java.util.ArrayDeque;
import java.util.Locale;

/** Elapsed times only. All labels come from closed sets, never ASR, model or tool output. */
final class TurnTrace {
    static final int CAPACITY = 12;
    static final String EMPTY_SUMMARY = "暂无记录";

    enum End {
        NATIVE_FINISH("native-tts-finish"), TIMER("timer"), SEND_FAILED("tts-send-failed"),
        REPLACED("tts-replaced"), CANCEL("cancel"), WAKE("wake"), ASR_FINAL("asr-final"), MIC("pc-mic"),
        PENDING_STOP("pending-stop"), RELOAD("reload"), DESTROY("destroy"),
        SHUTDOWN("shutdown"), STUCK("stuck"), DISMISS("overlay-dismissed");

        final String code;
        End(String code) { this.code = code; }
    }

    private static final class Active {
        final int seq;
        final long since;
        final SessionCommands command;
        long modelMs = -1, sentMs = -1, startMs = -1;
        boolean modelOk, localFailed;
        int tools, attempts, failures;

        Active(int seq, long since, SessionCommands command) {
            this.seq = seq;
            this.since = since;
            this.command = command;
        }
    }

    /** Playback snapshot with asynchronous persistence status for Binder readers. A missing observation has offset -1. */
    static final class Entry {
        final int seq, tools, attempts, failures;
        final long modelMs, sentMs, startMs, finishMs, totalMs;
        final boolean modelOk, ok;
        volatile boolean committed, pending;
        final String reason, summary;
        final End end;

        private Entry(Active turn, End end, long now, boolean paired, boolean committed) {
            this.end = end;
            this.committed = committed;
            seq = turn.seq;
            tools = turn.tools;
            attempts = turn.attempts;
            failures = turn.failures;
            modelMs = turn.modelMs;
            modelOk = turn.modelOk;
            sentMs = turn.sentMs;
            startMs = turn.startMs;
            totalMs = now - turn.since;
            finishMs = end == End.NATIVE_FINISH && paired ? totalMs : -1;
            if (turn.command == SessionCommands.STOP) {
                ok = false;
                reason = end.code;
                summary = "已结束连续对话 · 未播报 · 总 " + seconds(totalMs);
                return;
            }
            boolean local = turn.command != SessionCommands.NONE;
            boolean played = paired && startMs >= 0 && (end == End.NATIVE_FINISH || end == End.TIMER);
            ok = (local ? !turn.localFailed : modelOk) && played;
            if (ok && local) reason = turn.command == SessionCommands.TOPIC ? "change-topic" : "restart";
            else if (played && turn.localFailed) reason = "history-clear-failed";
            else if (played && !modelOk) reason = "model-failed";
            else reason = end.code;

            String model;
            if (local) model = turn.command == SessionCommands.TOPIC ? "换话题" : "重新开始";
            else if (modelMs < 0) model = "模型未返回";
            else model = (modelOk ? "模型 " : "模型失败 ") + seconds(modelMs);
            String speech;
            if (end == End.SEND_FAILED) speech = "播报发送失败";
            else if (startMs < 0) speech = sentMs < 0 ? "未播报" : "未确认开播";
            else if (finishMs < 0) speech = paired ? "已开播，结束未确认" : "播报中断";
            else speech = "播报 " + seconds(finishMs - startMs);
            String status;
            if (end == End.TIMER) status = ok ? "计时收尾" : "超时未完成";
            else if (end == End.SEND_FAILED || end == End.STUCK) status = "失败";
            else if (end != End.NATIVE_FINISH) status = "已取消";
            else status = ok ? "已完成" : "失败";
            summary = model + " · " + speech + " · 总 " + seconds(totalMs) + " · " + status;
        }

        private static String seconds(long ms) {
            return String.format(Locale.ROOT, "%.1fs", ms / 1000.0);
        }

        void persisted(boolean saved) {
            committed = saved;
            pending = false;
        }

        String diagnostic() {
            return "turn seq=" + seq + " modelMs=" + modelMs + " modelOk=" + modelOk
                    + " tools=" + tools + " attempts=" + attempts + " failures=" + failures + " sentMs=" + sentMs + " startMs=" + startMs
                    + " finishMs=" + finishMs + " totalMs=" + totalMs + " end=" + end.code
                    + " reason=" + reason + " ok=" + ok + " committed=" + committed;
        }
    }

    private final ArrayDeque<Entry> recent = new ArrayDeque<>(CAPACITY);
    private Active current;

    synchronized void begin(int seq, long now, SessionCommands command) {
        current = new Active(seq, now, command);
    }

    synchronized void model(long now, boolean ok, int tools) {
        model(now, ok, tools, tools, 0);
    }

    synchronized void model(long now, boolean ok, int tools, int attempts, int failures) {
        if (current == null) return;
        current.attempts = attempts;
        current.failures = failures;
        current.modelMs = now - current.since;
        current.modelOk = ok;
        current.tools = tools;
    }

    synchronized void clearFailed() {
        if (current != null) current.localFailed = true;
    }

    synchronized void sent(long now) {
        if (current != null) current.sentMs = now - current.since;
    }

    synchronized void started(long now) {
        if (current != null) current.startMs = now - current.since;
    }

    synchronized Entry finish(End end, long now, boolean paired, boolean committed) {
        if (current == null) return null;
        Entry result = new Entry(current, end, now, paired, committed);
        current = null;
        if (recent.size() == CAPACITY) recent.removeFirst();
        recent.addLast(result);
        return result;
    }

    synchronized int size() { return recent.size(); }
    synchronized Entry last() { return recent.peekLast(); }
    synchronized String lastSummary() { return recent.isEmpty() ? EMPTY_SUMMARY : recent.getLast().summary; }
}
