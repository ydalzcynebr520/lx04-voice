package com.lx04.ai;

/** Scheduling policy for keeping Mico's WakeupView alive while a slow model call is in flight. */
final class ThinkingOverlay {
    /** Patched Mico treats this exact text as display-only and resets WakeupView's 8s auto-dismiss. */
    static final String PLACEHOLDER = "深度思考中......";
    static final long FIRST_DELAY_MS = 4600L;
    /** Keep refresh below WakeupView's 8s auto-dismiss; 6.8s leaves 1.2s for UBUS/looper jitter. */
    static final long REFRESH_MS = 6800L;
    static final long RETRY_MS = 1600L;
    static final long SUPPRESS_POLL_MS = 2500L;
    /** Covers the largest configured deadline (aiTimeoutSec max 180s + 15s) with margin. */
    static final int MAX_POSTS = 32;
    static final int MAX_SEND_FAILURES = 3;

    private ThinkingOverlay() {}

    static boolean shouldPost(boolean available, boolean busy, boolean nativeSpeaking,
                              boolean replyTtsRequested, boolean finalReplyPending, int posts) {
        return available && busy && !nativeSpeaking && !replyTtsRequested
                && !finalReplyPending && posts >= 0 && posts < MAX_POSTS;
    }

    /** While video/music tools temporarily suppress the overlay, poll until suppression ends. */
    static long suppressionPollMs(long now, long suppressUntil) {
        if (now >= suppressUntil) return 0L;
        return Math.max(250L, Math.min(SUPPRESS_POLL_MS, suppressUntil - now));
    }
}
