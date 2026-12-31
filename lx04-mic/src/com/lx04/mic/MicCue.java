package com.lx04.mic;

/** Edges of verified microphone ownership. All times are monotonic milliseconds. */
final class MicCue {
    static final int RATE = 24000, DURATION_MS = 186;
    private boolean started;
    private long nextAt;

    // Repeated events cannot postpone or replay a cue. The player drops superseded edges.
    long edge(boolean start, long now) {
        if (started == start) return -1;
        started = start;
        long delay = Math.max(0, Math.min(240, nextAt - now));
        nextAt = now + delay + 240;
        return delay;
    }

    static short[] samples(boolean start) {
        short[] data = new short[RATE * DURATION_MS / 1000];
        for (int part = 0; part < 2; part++) {
            int offset = part * RATE * 94 / 1000;
            int count = RATE * (part == 0 ? 78 : 92) / 1000;
            double hz = (part == 0) == start ? 554.37 : 830.61;
            for (int i = 0; i < count; i++) {
                double phase = 2 * Math.PI * hz * i / RATE;
                double ramp = Math.min(1, Math.min(i / (RATE * .009), (count - 1 - i) / (RATE * .031)));
                double envelope = .5 - .5 * Math.cos(Math.PI * ramp);
                data[offset + i] = (short) (6900 * envelope * (Math.sin(phase) + .09 * Math.sin(2 * phase)));
            }
        }
        return data;
    }
}
