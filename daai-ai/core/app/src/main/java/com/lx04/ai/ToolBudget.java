package com.lx04.ai;

import java.util.HashMap;
import java.util.Map;
import java.util.function.Supplier;
import java.nio.charset.StandardCharsets;

/** One user turn across all protocol steps, including repeated call identifiers. */
final class ToolBudget {
    private static final int MAX_ATTEMPTS = 12, MAX_EXECUTIONS = 5, MAX_BYTES = 16 * 1024;
    private final long deadline;
    private final Map<String, AiTools.Outcome> results = new HashMap<>();
    private final Map<String, String> signatures = new HashMap<>();
    int attempts, executions, failures, bytes;

    ToolBudget(long millis) { deadline = System.nanoTime() + millis * 1000000L; }

    private AiTools.Outcome reject(String reason) {
        ++failures;
        return new AiTools.Outcome(false, reason);
    }

    private boolean expired() {
        return Thread.currentThread().isInterrupted() || System.nanoTime() - deadline >= 0;
    }

    AiTools.Outcome call(String id, String name, String arguments, Supplier<AiTools.Outcome> run) {
        if (++attempts > MAX_ATTEMPTS || expired()) return reject("工具调用已超出本轮限制");
        boolean identified = id != null && !id.trim().isEmpty();
        if (!identified && !name.matches("device_status|list_apps|list_running_apps|list_reminders|web_search|web_fetch|pc_get_system_info"))
            return reject("无法确认操作标识，请直接说出具体设备指令");
        if (name.length() > 64 || arguments.length() > 8192 || (identified && id.length() > 256))
            return reject("工具参数过长");
        String signature = name + "\n" + arguments;
        AiTools.Outcome outcome = identified ? results.get(id) : null;
        if (outcome != null) {
            if (!signature.equals(signatures.get(id))) return reject("重复的工具标识与操作不一致");
        } else {
            if (executions >= MAX_EXECUTIONS || bytes >= MAX_BYTES) return reject("已达本轮工具上限");
            ++executions;
            outcome = run.get();
            if (identified) {
                results.put(id, outcome);
                signatures.put(id, signature);
            }
        }
        if (!outcome.ok) ++failures;
        bytes += outcome.text.getBytes(StandardCharsets.UTF_8).length;
        if (bytes > MAX_BYTES || expired()) return reject("工具执行已结束，结果超出本轮限制");
        return outcome;
    }
}
