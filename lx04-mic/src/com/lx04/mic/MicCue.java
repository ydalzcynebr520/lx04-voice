package com.lx04.mic;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

/** Edges of verified microphone ownership. All times are monotonic milliseconds. */
final class MicCue {
    static final int RATE = 24000, DURATION_MS = 286;
    private static final int FIRST_MS = 112, GAP_MS = 28, SECOND_MS = 126;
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

    static boolean shouldPlay(boolean normalMode, boolean callIdle, boolean ringerNormal, int mediaVolume,
            boolean mediaMuted, boolean interruptionsAllowed, boolean masterMuted) {
        return normalMode && callIdle && ringerNormal && mediaVolume > 0 && !mediaMuted
                && interruptionsAllowed && !masterMuted;
    }

    static byte[] wav(boolean start) {
        short[] pcm = samples(start);
        int bytes = pcm.length * 2;
        ByteBuffer out = ByteBuffer.allocate(44 + bytes).order(ByteOrder.LITTLE_ENDIAN);
        out.put("RIFF".getBytes(StandardCharsets.US_ASCII)).putInt(36 + bytes);
        out.put("WAVEfmt ".getBytes(StandardCharsets.US_ASCII)).putInt(16);
        out.putShort((short) 1).putShort((short) 1).putInt(RATE).putInt(RATE * 2);
        out.putShort((short) 2).putShort((short) 16);
        out.put("data".getBytes(StandardCharsets.US_ASCII)).putInt(bytes);
        for (short sample : pcm) out.putShort(sample);
        return out.array();
    }

    static short[] samples(boolean start) {
        short[] data = new short[RATE * DURATION_MS / 1000];
        int[] offsets = {0, RATE * (FIRST_MS + GAP_MS) / 1000};
        int[] counts = {RATE * FIRST_MS / 1000, RATE * SECOND_MS / 1000};
        for (int part = 0; part < 2; part++) {
            int offset = offsets[part];
            int count = counts[part];
            double hz = ((part == 0) == start) ? 554.37 : 830.61;
            for (int i = 0; i < count; i++) {
                double phase = 2 * Math.PI * hz * i / RATE;
                double ramp = Math.min(1, Math.min(i / (RATE * .012), (count - 1 - i) / (RATE * .036)));
                double envelope = .5 - .5 * Math.cos(Math.PI * ramp);
                data[offset + i] = (short) (5600 * envelope * (Math.sin(phase) + .06 * Math.sin(2 * phase)));
            }
        }
        return data;
    }
}
