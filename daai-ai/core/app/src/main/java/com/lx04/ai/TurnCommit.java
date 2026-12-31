package com.lx04.ai;

/** Main-thread, single-use candidate. Playback correlation is required even for the timer. */
final class TurnCommit {
    static final class Pair {
        final long generation;
        final String user, reply;

        Pair(long generation, String user, String reply) {
            this.generation = generation;
            this.user = user;
            this.reply = reply;
        }
    }

    private Pair pending;

    void sent(long generation, String user, String reply, boolean ok, boolean sent) {
        pending = null;
        if (sent && ok && user != null && !user.trim().isEmpty() && reply != null && !reply.trim().isEmpty()) {
            pending = new Pair(generation, user, reply);
        }
    }

    Pair finish(TurnTrace.End end, boolean started) {
        Pair pair = pending;
        pending = null;
        if (!started || (end != TurnTrace.End.NATIVE_FINISH && end != TurnTrace.End.TIMER)) return null;
        return pair;
    }

    void cancel() {
        pending = null;
    }
}
