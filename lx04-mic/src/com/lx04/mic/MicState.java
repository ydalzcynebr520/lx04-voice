package com.lx04.mic;

import java.io.Closeable;
import java.io.IOException;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

/** Only the main looper changes requests. Workers report results for their original generation. */
final class MicState {
    static final long PEER_TIMEOUT_MS = 20000;
    volatile boolean on, ready, restored, held, capturing, cleanupFailed;
    enum Call { UNKNOWN, IDLE, ACTIVE }
    volatile Call call = Call.UNKNOWN;
    volatile String peer;
    volatile String clockError;
    volatile int generation;

    enum Phase { STANDBY, PREPARING, WAITING, CONNECTING, STREAMING, CALL }

    Phase phase() {
        if (!on) return Phase.STANDBY;
        if (call == Call.ACTIVE) return Phase.CALL;
        if (!ready || call == Call.UNKNOWN) return Phase.PREPARING;
        if (peer == null) return Phase.WAITING;
        return capturing ? Phase.STREAMING : Phase.CONNECTING;
    }

    // Keep the lease through OFF until the old tinycap has actually closed.
    boolean release(int gen) {
        if (on || gen != generation || !held || cleanupFailed) return false;
        held = false;
        return true;
    }

    boolean request(boolean enable) {
        if (enable == on) return false; // repeated ON must not renew the deadline
        if (enable) held = true;
        ready = restored = capturing = false;
        peer = null;
        generation++;
        on = enable;
        return true;
    }

    boolean active(int gen) { return on && gen == generation; }

    boolean listening(int gen) {
        return active(gen) && ready && peer != null && call == Call.IDLE;
    }

    void suspend() { ready = capturing = false; }

    /** Only telephony/ringtone modes are a safe mode-only call signal. Communication mode is
     * intentionally ignored because PC VoIP playback may use it without owning this microphone. */
    static boolean deviceCallMode(int mode) {
        return mode == 1 || mode == 2; // MODE_RINGTONE or MODE_IN_CALL
    }

    static Call callSnapshot(boolean deviceCallMode, int headsetAudio) {
        if (deviceCallMode || headsetAudio > 0) return Call.ACTIVE;
        return headsetAudio == 0 ? Call.IDLE : Call.UNKNOWN;
    }

    boolean waiting(int gen) { return active(gen) && peer == null; }

    interface Shell { String run(String command) throws IOException; }

    // A single server thread replaces the listening socket with the accepted socket.
    static final class Links {
        private int epoch;
        private Closeable socket;

        synchronized int epoch() { return epoch; }
        synchronized boolean register(int token, Closeable next) {
            if (token != epoch) return false;
            socket = next;
            return true;
        }
        synchronized Closeable cancel() {
            epoch++;
            Closeable old = socket;
            socket = null;
            return old;
        }
    }

    static final class Pairing {
        private volatile long until;
        long begin(long now, long duration) { return until = now + duration; }
        boolean active(long now) { return until != 0 && now < until; }
        boolean finish(long deadline) {
            if (deadline != until) return false;
            until = 0;
            return true;
        }
        void cancel() { until = 0; }
    }

    static boolean validSeconds(long seconds) { return seconds > 1766000000L && seconds < 4000000000L; }

    static String syncClock(long seconds, LongSupplier millis, BooleanSupplier current, Shell shell) {
        if (!validSeconds(seconds)) return "电脑时间超出范围";
        long local = millis.getAsLong() / 1000;
        if (validSeconds(local) && Math.abs(seconds - local) > 86400) return "校时偏差超过一天";
        if (!current.getAsBoolean()) return null;
        try {
            shell.run("date -u @" + seconds);
        } catch (IOException e) {
            return "校时命令失败或超时";
        }
        long actual = millis.getAsLong() / 1000;
        return validSeconds(actual) && Math.abs(seconds - actual) <= 5 ? null : "校时回读不符";
    }

    /** Process identity survives exec. Losing the stream is not proof of exit. */
    static final class CaptureProcess {
        // Field 22 follows pid and the parenthesized comm, which may itself contain spaces.
        private static final String START_TIME = "set -- ${stat##*) }; "
                + "case \"${20}\" in ''|*[!0-9]*) exit 1;; esac; ";
        static final String HANDSHAKE = "stat=$(cat /proc/$$/stat) || exit 1; "
                + START_TIME + "echo \"$$ ${20}\"; "
                + "read answer && [ \"$answer\" = go ] || exit 1; ";
        private final int pid;
        private final long started;
        private boolean exited;

        CaptureProcess(String identity) throws IOException {
            String[] fields = identity.split(" ");
            try {
                if (fields.length != 2) throw new IOException("missing capture identity");
                pid = Integer.parseInt(fields[0]);
                started = Long.parseLong(fields[1]);
                if (pid <= 1 || started <= 0) throw new IOException("invalid capture identity");
            } catch (NumberFormatException e) {
                throw new IOException("invalid capture identity", e);
            }
        }

        void stop(Shell shell) throws IOException {
            if (exited) return;
            // Signal only the original tinycap. No acknowledgement on ambiguous reads.
            String result = shell.run("d=/proc/" + pid + "; sent=; [ -r /proc/$$/stat ] || exit 1; "
                    + "for i in 1 2 3 4 5 6 7 8 9 10; do "
                    + "if [ ! -d $d ]; then echo gone; exit; fi; "
                    + "stat=$(cat $d/stat 2>/dev/null) || continue; " + START_TIME
                    + "if [ \"${20}\" != " + started + " ]; then echo gone; exit; fi; "
                    + "if [ -z \"$sent\" ] && grep -qx tinycap $d/comm 2>/dev/null; then "
                    + "kill " + pid + " 2>/dev/null && sent=1; fi; sleep 0.1; done");
            if (!"gone".equals(result)) throw new IOException("capture exit unconfirmed");
            exited = true;
        }
    }

    /** Retry both transport failures and delayed init transitions. Never infer success from command exit. */
    static boolean ensure(boolean running, BooleanSupplier current, Shell shell) throws IOException {
        String expected = running ? "running" : "stopped";
        String query = "getprop init.svc.mivpm";
        String change = (running ? "start mivpm; sleep 0.8; " : "stop mivpm; sleep 0.5; ") + query;
        IOException last = null;
        for (int attempt = 0; attempt < 3 && current.getAsBoolean(); attempt++) {
            try {
                String before = shell.run(query).trim();
                if (expected.equals(before)) return current.getAsBoolean();
                if (!current.getAsBoolean()) return false;
                // init can still be processing the preceding start/stop.
                boolean pending = running ? "starting".equals(before) || "restarting".equals(before)
                        : "stopping".equals(before);
                String state = shell.run(pending ? "sleep 0.4; " + query : change).trim();
                if (expected.equals(state)) return current.getAsBoolean();
                last = new IOException("expected " + expected + ", got " + state);
            } catch (IOException e) {
                last = e;
            }
        }
        if (last != null && current.getAsBoolean()) throw last;
        return false;
    }
}
