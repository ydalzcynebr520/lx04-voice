package com.lx04.mic;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Random;

/** Desktop self-check on synthetic audio: java -cp out/test com.lx04.mic.SelfTest */
public class SelfTest {
    public static void main(String[] args) throws Exception {
        echo();
        adpcm();
        net();
        switching();
        captureExit();
        callAndRecheck();
        connections();
        pairing();
        clock();
        cues();
        overlay();
        broadcast();
        System.out.println("all passed");
    }

    /** Noise-like playback reaches the microphone late and filtered, with a quiet room behind it. */
    private static void echo() {
        Random random = new Random(1);
        int n = 16000 * 12, late = 900;
        float[] played = new float[n], mic = new float[n], path = new float[400];
        for (int i = 0; i < path.length; i++) path[i] = (float) (random.nextGaussian() * 0.3 * Math.exp(-i / 60.0));
        float low = 0;
        for (int i = 0; i < n; i++) played[i] = low = 0.7f * low + (float) random.nextGaussian() * 0.02f;
        for (int i = late + path.length; i < n; i++) {
            for (int k = 0; k < path.length; k++) mic[i] += path[k] * played[i - late - k];
            mic[i] += (float) random.nextGaussian() * 1e-4f;
        }
        Echo echo = new Echo();
        float[] block = new float[320], cleaned = new float[n];
        for (int i = 0; i + 320 <= n; i += 320) {
            echo.reference(Arrays.copyOfRange(played, i, i + 320));
            System.arraycopy(mic, i, block, 0, 320);
            echo.process(block);
            System.arraycopy(block, 0, cleaned, i, 320);
        }
        double reduction = 10 * Math.log10(energy(mic, n - 48000, n) / energy(cleaned, n - 48000, n));
        System.out.printf("echo: aligned=%b, reduced by %.1f dB%n", echo.aligned(), reduction);
        if (!echo.aligned() || reduction < 20) throw new AssertionError("echo not removed");
    }

    private static void adpcm() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        Adpcm coder = new Adpcm(out);
        for (int i = 0; i < 6400; i++) coder.write((int) Math.round(8000 * Math.sin(2 * Math.PI * 440 * i / 16000)));
        int size = out.size();
        for (int i = 0; i < 640; i++) coder.write(0);
        byte[] b = out.toByteArray();
        System.out.printf("adpcm: %d samples in %d bytes%n", 6400, size);
        if (size != 3200 || b.length != 3520) throw new AssertionError("packet size");
        // First 40 ms of the rounded 440 Hz reference used by the PC decoder.
        if (Arrays.hashCode(Arrays.copyOf(b, 320)) != 0x6997b840) throw new AssertionError("ADPCM reference");
    }

    private static void net() {
        String sample = "  sl  local_address rem_address   st tx_queue rx_queue\n"
                + "   0: 00000000000000000000000000000000:15B3 00000000000000000000000000000000:0000 0A 00000000:00000000\n"
                + "   2: 0000000000000000FFFF00000100007F:9122 0000000000000000FFFF00000100007F:15B3 01 00000000:00000000\n"
                + "  13: 0000000000000000FFFF00001E0200C0:15B3 0000000000000000FFFF0000140200C0:FB7A 01 00000000:00000000\n";
        if (!"192.0.2.20".equals(Net.adbPeer(sample))) throw new AssertionError("adb peer parse");
        if (Net.adbPeer("2: 0000000000000000FFFF00000100007F:9122 0000000000000000FFFF00000100007F:15B3 01") != null)
            throw new AssertionError("loopback peer accepted");
        String other = "3: 140200C0:15b3 1E0200C0:FB7A 01\n";
        if (!"192.0.2.30".equals(Net.adbPeer(other + other)) || Net.adbPeer(sample + other) != null
                || Net.adbPeer("3: 0601A8C0:15B3 0100007F:FB7A 01") != null)
            throw new AssertionError("ambiguous or loopback peer");
        String fw = Net.firewall("192.0.2.30", "192.0.2.20");
        if (fw == null || !fw.contains("-s 192.0.2.30 -j ACCEPT") || !fw.contains("-D INPUT -s 192.0.2.20")
                || !fw.contains("-i lo -j ACCEPT") || !fw.contains("iptables ip6tables")
                || !fw.contains("valid $b && $t -w -I INPUT 1") || fw.contains("-F INPUT")
                || fw.indexOf("-A $b -j DROP") > fw.indexOf("-I INPUT") || fw.length() > 4000)
            throw new AssertionError("firewall command: " + fw);
        for (String bad : new String[] {null, "", "1.2.3.4;reboot", "127.0.0.1", "::1", ":", "256.1.1.1",
                "1.02.3.4", "10.1", "0.0.0.0", "255.255.255.255", "10.0.0.1/0"})
            if (Net.firewall(bad, null) != null) throw new AssertionError("bad firewall input: " + bad);
        if (Net.firewall("192.0.2.30", "bad;reboot").contains("reboot"))
            throw new AssertionError("bad previous IP");
        System.out.println("net: peer and firewall ok");
    }

    private static void broadcast() {
        byte[] nonce = hexBytes("0011223344556677");
        byte[] req = BroadcastControl.request(BroadcastControl.ACTION_ON, 0x12345678, nonce);
        if (req == null || !toHex(req).equals(
                "4C5830344D494331011234567800112233445566779E3097483160C97D07F771AB7E998207"))
            throw new AssertionError("broadcast request vector: " + toHex(req));
        if (BroadcastControl.action(req, req.length) != BroadcastControl.ACTION_ON
                || BroadcastControl.seq(req) != 0x12345678
                || !Arrays.equals(BroadcastControl.nonce(req), nonce)
                || !"0011223344556677".equals(BroadcastControl.nonceKey(nonce)))
            throw new AssertionError("broadcast request parse");
        byte[] tampered = req.clone();
        tampered[20] ^= 1;
        if (BroadcastControl.action(tampered, tampered.length) != 0
                || BroadcastControl.action(req, req.length - 1) != 0
                || BroadcastControl.request(9, 1, nonce) != null
                || BroadcastControl.request(1, 1, new byte[7]) != null)
            throw new AssertionError("broadcast validation");
        byte[] off = BroadcastControl.request(BroadcastControl.ACTION_OFF, 0x01020304,
                hexBytes("a1b2c3d4e5f60718"));
        if (!toHex(off).equals(
                "4C5830344D4943310201020304A1B2C3D4E5F6071872A6893C0FE564C00F0D5AA06851E45A"))
            throw new AssertionError("broadcast OFF vector");
        byte[] ack = BroadcastControl.ack(BroadcastControl.ACTION_ON, 0x12345678, nonce, 0);
        if (!toHex(ack).equals(
                "4C5830344D4943318112345678001122334455667700770295F9D17E400A6BB3BF6C2BD70C09")
                || !BroadcastControl.verifyAck(ack, ack.length, BroadcastControl.ACTION_ON, 0x12345678, nonce))
            throw new AssertionError("broadcast ack vector");
        byte[] badAck = ack.clone();
        badAck[21] = 1;
        if (BroadcastControl.verifyAck(badAck, badAck.length, BroadcastControl.ACTION_ON, 0x12345678, nonce)
                || BroadcastControl.verifyAck(ack, ack.length, BroadcastControl.ACTION_ON, 1, nonce))
            throw new AssertionError("broadcast ack rejection");
        System.out.println("broadcast: request/ack/hmac ok");
    }

    private static byte[] hexBytes(String text) {
        byte[] out = new byte[text.length() / 2];
        for (int i = 0; i < out.length; i++)
            out[i] = (byte) Integer.parseInt(text.substring(2 * i, 2 * i + 2), 16);
        return out;
    }

    private static String toHex(byte[] data) {
        if (data == null) return "null";
        StringBuilder text = new StringBuilder(data.length * 2);
        for (byte b : data) {
            text.append(Character.forDigit((b >> 4) & 15, 16));
            text.append(Character.forDigit(b & 15, 16));
        }
        return text.toString().toUpperCase(java.util.Locale.ROOT);
    }

    private static void switching() throws Exception {
        MicState s = new MicState();
        s.call = MicState.Call.IDLE;
        if (s.on || s.ready || s.request(false) || !s.request(true)) throw new AssertionError("standby");
        int gen = s.generation;
        if (s.request(true) || !s.waiting(gen) || MicState.PEER_TIMEOUT_MS != 20000)
            throw new AssertionError("duplicate ON renewed timeout");
        int[] attempts = {0};
        s.ready = MicState.ensure(false, () -> s.active(gen), cmd -> {
            if (cmd.startsWith("getprop")) return attempts[0] < 2 ? "running" : "stopping";
            if (cmd.startsWith("sleep 0.4;")) {
                attempts[0]++;
                return "stopped";
            }
            if (!cmd.startsWith("stop mivpm;") || !cmd.endsWith("getprop init.svc.mivpm"))
                throw new AssertionError(cmd);
            if (++attempts[0] == 1) throw new IOException("transient");
            return attempts[0] == 2 ? "stopping" : "stopped\n";
        });
        if (!s.ready || attempts[0] != 3) throw new AssertionError("stop retry");
        if (s.phase() != MicState.Phase.WAITING || !s.held) throw new AssertionError("wait");
        s.peer = "PC";
        if (s.phase() != MicState.Phase.CONNECTING) throw new AssertionError("link without PCM");
        s.capturing = true;
        if (s.phase() != MicState.Phase.STREAMING) throw new AssertionError("stream");
        s.call = MicState.Call.ACTIVE;
        if (s.phase() != MicState.Phase.CALL) throw new AssertionError("phone call");
        s.call = MicState.Call.IDLE;
        if (s.waiting(gen) || !s.request(false) || s.ready || s.peer != null || !s.request(true)
                || s.active(gen) || s.waiting(gen)) throw new AssertionError("stale link/timeout");
        int next = s.generation;
        if (s.release(next - 1) || !s.held || s.capturing || s.phase() != MicState.Phase.PREPARING)
            throw new AssertionError("stale release");
        if (!MicState.ensure(false, () -> true, cmd -> {
            if (!cmd.startsWith("getprop")) throw new AssertionError("redundant stop");
            return "stopped";
        })) throw new AssertionError("already stopped");
        if (MicState.ensure(false, () -> s.active(next), cmd -> {
            s.request(false);
            return "stopped";
        })) throw new AssertionError("stale ON became ready");
        if (!s.held || !s.release(s.generation) || s.release(s.generation)
                || s.phase() != MicState.Phase.STANDBY) throw new AssertionError("close then release");
        attempts[0] = 0;
        if (!MicState.ensure(true, () -> !s.on, cmd -> {
            if (cmd.startsWith("getprop")) return "stopped";
            if (!cmd.startsWith("start mivpm;")) throw new AssertionError(cmd);
            if (++attempts[0] == 1) throw new IOException("transient");
            return "running";
        }) || attempts[0] != 2) throw new AssertionError("start retry");
        if (!MicState.ensure(true, () -> !s.on, cmd -> {
            if (!cmd.startsWith("getprop")) throw new AssertionError("already running");
            return "running";
        })) throw new AssertionError("standby recovery");
        for (boolean running : new boolean[] {false, true}) {
            attempts[0] = 0;
            try {
                MicState.ensure(running, () -> true, cmd -> {
                    if (!cmd.startsWith("getprop")) attempts[0]++;
                    return "restarting";
                });
                throw new AssertionError("accepted unverified transition");
            } catch (IOException expected) {
                if (attempts[0] != 3) throw new AssertionError("retry bound");
            }
        }
        System.out.println("mic: generations, peer timeout and mivpm retries ok");
    }

    private static void callAndRecheck() {
        if (!MicState.deviceCallMode(1) || !MicState.deviceCallMode(2)
                || MicState.deviceCallMode(0) || MicState.deviceCallMode(3))
            throw new AssertionError("call mode classification");
        MicState s = new MicState();
        s.request(true);
        int gen = s.generation;
        s.ready = true;
        s.peer = "PC";
        if (s.listening(gen)) throw new AssertionError("unknown after restart");
        for (MicState.Call call : new MicState.Call[]{MicState.callSnapshot(true, 0),
                MicState.callSnapshot(false, 2), MicState.callSnapshot(false, -1)}) {
            s.call = call;
            if (s.listening(gen) || call == MicState.Call.IDLE) throw new AssertionError("call missed");
        }
        s.call = MicState.callSnapshot(false, 0);
        if (!s.listening(gen)) throw new AssertionError("idle recovery");
        s.capturing = true;
        s.suspend();
        if (s.listening(gen) || s.capturing || s.peer == null || !s.held)
            throw new AssertionError("stale readiness");
        s.call = MicState.Call.ACTIVE;
        s.ready = true;
        if (s.listening(gen)) throw new AssertionError("recheck overrode call");
        s.call = MicState.Call.IDLE;
        if (!s.listening(gen)) throw new AssertionError("recheck recovery");
        s.suspend();
        s.request(false);
        if (s.active(gen) || s.listening(gen)) throw new AssertionError("OFF during recheck");
        System.out.println("mic: call snapshots and suspended readiness ok");
    }

    private static void connections() {
        MicState.Links links = new MicState.Links();
        MicState s = new MicState();
        ByteArrayOutputStream listener = new ByteArrayOutputStream(), pc = new ByteArrayOutputStream();
        int early = links.epoch();
        if (!links.register(early, listener) || !links.register(early, pc)) throw new AssertionError("accept");
        s.request(true);
        if (early != links.epoch() || !s.active(s.generation)) throw new AssertionError("early ACK");
        int old = s.generation;
        s.request(false);
        if (links.cancel() != pc) throw new AssertionError("pending socket lost");
        s.request(true);
        if (early == links.epoch() || s.active(old) || links.register(early, pc))
            throw new AssertionError("crossed OFF");
        int accepting = links.epoch();
        links.register(accepting, listener);
        if (links.cancel() != listener || links.register(accepting, pc))
            throw new AssertionError("OFF between accept and registration");
        System.out.println("link: early ACK and OFF during accept or pending ok");
    }

    private static void pairing() {
        MicState.Pairing p = new MicState.Pairing();
        long old = p.begin(10, 120), next = p.begin(20, 120);
        if (p.finish(old) || !p.active(139) || p.active(140) || !p.finish(next) || p.active(100))
            throw new AssertionError("pair timeout");
        long pending = p.begin(200, 120);
        p.cancel();
        if (p.active(210) || p.finish(pending)) throw new AssertionError("late pair timer");
        System.out.println("pairing: renewal, timeout and early completion ok");
    }

    private static void clock() {
        long target = 1800000000L;
        MicState.Shell reject = cmd -> { throw new AssertionError("unexpected clock write"); };
        for (long invalid : new long[]{1700000001L, 1766000000L, 4000000000L, Long.MAX_VALUE}) {
            if (MicState.syncClock(invalid, () -> 0, () -> true, reject) == null)
                throw new AssertionError("invalid clock accepted");
        }
        if (MicState.syncClock(target, () -> (target - 86401) * 1000, () -> true, reject) == null)
            throw new AssertionError("clock jump");
        MicState.syncClock(target, () -> 0, () -> false, reject);
        if (MicState.syncClock(target, () -> 0, () -> true, cmd -> "") == null
                || MicState.syncClock(target, () -> 0, () -> true, cmd -> { throw new IOException(); }) == null)
            throw new AssertionError("clock not verified");
        long[] actual = {0};
        if (MicState.syncClock(target, () -> actual[0], () -> true, cmd -> {
            if (!cmd.equals("date -u @" + target)) throw new AssertionError("clock units");
            actual[0] = (target + 2) * 1000;
            return "";
        }) != null) throw new AssertionError("clock recovery");
        System.out.println("clock: bounds, stale session, skew and readback ok");
    }

    private static void captureExit() throws Exception {
        for (String invalid : new String[]{"0 12", "123", "123 0", "123 abc"}) {
            try {
                new MicState.CaptureProcess(invalid);
                throw new AssertionError("bad identity");
            } catch (IOException expected) { }
        }
        MicState s = new MicState();
        s.request(true);
        s.request(false);
        int off = s.generation;
        MicState.CaptureProcess process = new MicState.CaptureProcess("123 9876");
        for (String response : new String[]{null, "", "pending"}) {
            try {
                process.stop(cmd -> {
                    if (!cmd.contains("d=/proc/123;") || !cmd.contains("!= 9876")
                            || !cmd.contains("grep -qx tinycap") || !cmd.contains("kill 123 "))
                        throw new AssertionError("identity missing");
                    if (response == null) throw new IOException("transport");
                    return response;
                });
                throw new AssertionError("unconfirmed exit");
            } catch (IOException expected) {
                s.cleanupFailed = true;
                if (s.release(off) || !s.held) throw new AssertionError("early release");
            }
        }
        s.request(true);
        process.stop(cmd -> "gone");
        s.cleanupFailed = false;
        process.stop(cmd -> { throw new AssertionError("repeat signal"); });
        if (s.release(off) || !s.held) throw new AssertionError("released new generation");
        s.request(false);
        new MicState.CaptureProcess("124 9999").stop(cmd -> "gone");
        if (!s.release(s.generation)) throw new AssertionError("exit not released");
        System.out.println("capture: partial startup, delayed exit, lost transport and restart ok");
    }

    private static void cues() {
        MicCue cue = new MicCue();
        if (cue.edge(false, 0) != -1 || cue.edge(true, 1) != 0 || cue.edge(true, 100) != -1
                || cue.edge(false, 151) != 90 || cue.edge(false, 300) != -1
                || cue.edge(true, 1000) != 0 || cue.edge(false, 1300) != 0)
            throw new AssertionError("edge throttling");
        for (boolean on : new boolean[]{true, false}) {
            short[] x = MicCue.samples(on);
            byte[] file = MicCue.wav(on);
            ByteBuffer wav = ByteBuffer.wrap(file).order(ByteOrder.LITTLE_ENDIAN);
            if (file.length != 44 + 2 * x.length || wav.getInt(4) != file.length - 8
                    || !"RIFF".equals(new String(file, 0, 4, StandardCharsets.US_ASCII))
                    || !"WAVEfmt ".equals(new String(file, 8, 8, StandardCharsets.US_ASCII))
                    || wav.getInt(16) != 16 || wav.getShort(20) != 1 || wav.getShort(22) != 1
                    || wav.getInt(24) != MicCue.RATE || wav.getInt(28) != MicCue.RATE * 2
                    || wav.getShort(32) != 2 || wav.getShort(34) != 16
                    || !"data".equals(new String(file, 36, 4, StandardCharsets.US_ASCII))
                    || wav.getInt(40) != 2 * x.length) throw new AssertionError("cue WAV header");
            for (int i = 0; i < x.length; i++)
                if (wav.getShort(44 + i * 2) != x[i]) throw new AssertionError("cue WAV payload");
            int max = 0, first = 0, second = 0;
            for (int i = 1; i < x.length; i++) {
                max = Math.max(max, Math.abs(x[i]));
                if (x[i - 1] <= 0 && x[i] > 0) {
                    if (i < MicCue.RATE * 130 / 1000) first++; else second++;
                }
            }
            if (x[0] != 0 || x[x.length - 1] != 0 || max < 4800 || max > 6200
                    || x.length < MicCue.RATE / 4 || x.length > MicCue.RATE / 3 || (first < second) != on)
                throw new AssertionError("cue shape, pitch or level");
        }
        if (!MicCue.shouldPlay(true, true, true, 3, false, true, false)
                || MicCue.shouldPlay(false, true, true, 3, false, true, false)
                || MicCue.shouldPlay(true, false, true, 3, false, true, false)
                || MicCue.shouldPlay(true, true, false, 3, false, true, false)
                || MicCue.shouldPlay(true, true, true, 3, true, true, false)
                || MicCue.shouldPlay(true, true, true, 0, false, true, false)
                || MicCue.shouldPlay(true, true, true, 3, false, false, false)
                || MicCue.shouldPlay(true, true, true, 3, false, true, true))
            throw new AssertionError("cue media policy");
        System.out.println("cue: edges, mute policy, WAV, pitch, duration and peak ok");
    }

    private static void overlay() {
        for (int w : new int[]{320, 480, 800}) {
            for (int h : new int[]{240, 384, 480}) {
                OrbBounds b = new OrbBounds(w, h);
                if (b.x(-100) < b.left || b.x(2000) + b.width > w - b.left || b.y(-50) < b.top
                        || b.y(2000) + b.height >= h || b.y(0) > b.y(h))
                    throw new AssertionError("window offscreen");
            }
        }
        OrbBounds large = new OrbBounds(800, 480);
        OrbBounds locked = new OrbBounds(800, 480, true);
        OrbBounds tiny = new OrbBounds(100, 50);
        OrbBounds portrait = new OrbBounds(480, 800);
        if (!large.matches(800, 480, false) || large.matches(480, 800, false)
                || large.matches(800, 480, true) || !locked.matches(800, 480, true)
                || portrait.x(large.right) + portrait.width > 480
                || large.y(portrait.bottom) + large.height > 480)
            throw new AssertionError("stale bounds after rotation or lock");
        for (int size = 1; size < 100; size++) {
            OrbBounds small = new OrbBounds(size, size, true);
            if (small.right + small.width > size || small.bottom + small.height > size)
                throw new AssertionError("small display margins");
        }
        if (large.width < 410 || large.height < 108 || locked.width >= large.width || locked.height >= large.height
                || tiny.width > 100 || tiny.height > 50
                || OrbBounds.hide("com.lx04.ai.settings/.MainActivity")
                || OrbBounds.hide("StatusBar") || OrbBounds.hide("com.xiaomi.micolauncher/.Launcher")
                || OrbBounds.lockScreen("com.xiaomi.micolauncher/.Launcher")
                || !OrbBounds.lockScreen("com.xiaomi.micolauncher/.LockScreenActivity")
                || !OrbBounds.lockScreen("com.android.systemui/.Keyguard"))
            throw new AssertionError("window policy");
        System.out.println("orb: limits and foreground policy ok");
    }

    private static double energy(float[] x, int from, int to) {
        double s = 0;
        for (int i = from; i < to; i++) s += x[i] * x[i];
        return s;
    }
}
