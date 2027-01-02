package com.lx04.ai;

/** Main-thread correlation for Mico's unnumbered SpeechManager callbacks. */
final class ReplyPlayback {
    private String expected;
    private long sentAt;
    private long matchedAt;
    private long startedAt;

    void begin(String reply, long now) {
        expected = reply;
        sentAt = now;
        matchedAt = startedAt = -1;
    }

    void reset() {
        begin(null, 0);
    }

    boolean request(String content, long observedAt) {
        if (expected == null || observedAt < sentAt) return false;
        // A delayed thinking placeholder must never clear the final reply's matched/started state.
        if (AsrParser.isThinkingPlaceholder(content)) return false;
        if (!AsrParser.matchesReply(content, expected)) {
            // A reminder or an older request can replace the current stock TTS.
            // Its untagged playback callbacks cannot establish our follow-up state.
            matchedAt = startedAt = -1;
            return false;
        }
        if (matchedAt < 0) matchedAt = observedAt;
        return true;
    }

    boolean start(long observedAt) {
        if (expected == null || matchedAt < 0 || observedAt < matchedAt || startedAt >= 0) return false;
        startedAt = observedAt;
        return true;
    }

    boolean started() {
        return expected != null && startedAt >= 0;
    }

    boolean finish(long observedAt) {
        if (expected == null || startedAt < 0 || observedAt - startedAt < 100L
                || observedAt - sentAt < 500L) return false;
        reset();
        return true;
    }
}
