package com.lx04.mic;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.BluetoothServerSocket;
import android.bluetooth.BluetoothSocket;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.media.AudioManager;
import android.net.wifi.WifiManager;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.SocketException;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Timer;
import java.util.TimerTask;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledFuture;
import java.util.function.BooleanSupplier;

/** Sends 16 kHz mono audio to a paired PC over RFCOMM, switching mivpm/tinycap on demand. */
public class MicService extends Service {
    static final int CHANNEL = 22, RATE = 16000;
    static final String ACTION_MIC_ON = "com.lx04.mic.action.MIC_ON";
    static final String ACTION_MIC_OFF = "com.lx04.mic.action.MIC_OFF";
    /** Speech measured -37 dBFS RMS on this unit, too quiet for dictation: +18 dB. */
    private static final int GAIN = 8;
    private static final String TRUSTED_KEY = "pc_ip";

    static final MicState state = MicStatusProvider.STATE;
    static volatile boolean clean = true;
    // This lock is for worker threads only, including the tail of a previous service instance.
    private static final Object AUDIO_LOCK = new Object();
    private static final Object FIREWALL_LOCK = new Object();
    static volatile BluetoothDevice player;
    private static volatile MicService self;
    private final MicState.Pairing pairing = new MicState.Pairing();
    private Runnable pairTimeout;
    private static final int PAIRING_SECONDS = 120;
    static volatile boolean visible;
    /** False when root ADB on port 5555 could not be restricted to the trusted PC + loopback. */
    static volatile boolean guarded;
    private volatile Echo echo;
    private static volatile Tinycap micCapture; // retained across service recreation until exit is confirmed
    private volatile Tinycap playCapture;
    private BluetoothProfile headset;
    private int callRetries;
    private final Runnable pollCall = this::refreshCall;
    private final MicState.Links links = new MicState.Links();
    private Thread serverThread, keeperThread, meterThread, controlThread;
    private volatile DatagramSocket controlSocket;
    private final LinkedHashSet<String> seenNonces = new LinkedHashSet<>();
    private WifiManager.WifiLock wifiLock;
    private WifiManager.MulticastLock multicastLock;
    static volatile boolean controlReady;
    private volatile long lastFrame;
    private static final String CALL_AUDIO = "android.bluetooth.headsetclient.profile.action.AUDIO_STATE_CHANGED";
    private static final String CALL_LINK = "android.bluetooth.headsetclient.profile.action.CONNECTION_STATE_CHANGED";
    static final Meter mic = new Meter(RATE, 512), play = new Meter(48000, 1024);

    private static final String TAG = "lx04-mic";
    private static final int A2DP_SINK = 11, HEADSET_CLIENT = 16;
    // The tinycap command line is adapted from LX04-BRIDGE, host/hw_capture.py (Apache-2.0, see NOTICE).
    // mivpm is stopped by setPcMic() before tinycap starts, never inside this long-lived command.
    private static final String CAPTURE = "sleep 0.18; "
            + "exec tinycap /proc/self/fd/1 -D 0 -d 1 -c 1 -r 48000 -b 16 -T 86400 2>/dev/null";
    /** The sound card's own playback loopback: feeds the output meter and the echo canceller. */
    private static final String LOOPBACK =
            "exec tinycap /proc/self/fd/1 -D 0 -d 3 -c 2 -r 48000 -b 16 -T 86400 2>/dev/null";

    private final BluetoothAdapter bluetooth = BluetoothAdapter.getDefaultAdapter();
    private volatile BluetoothProfile sink;
    private volatile boolean discoverable = true; // may be left over from an earlier run
    private boolean woken;
    private Handler main;
    // Cleanup of a previous service instance must finish before the next switch.
    private static final ExecutorService io = Executors.newSingleThreadExecutor(r -> new Thread(r, "mic-switch"));
    private static final ExecutorService disconnects = Executors.newSingleThreadExecutor(r -> new Thread(r, "mic-disconnect"));
    private static final ExecutorService clock = Executors.newSingleThreadExecutor(r -> new Thread(r, "mic-clock"));
    private volatile Adb clockRequest;
    private static volatile Adb switching;
    private CuePlayer cues;
    private boolean registered;
    private Thread monitorThread;

    private boolean restoring;
    private MicState.Phase lastPhase;
    private MicState.Call lastCall;
    private Runnable noPeerTimeout;
    private final Runnable retryRestore = () -> restore("retry");
    private final Runnable checkStream = new Runnable() {
        @Override public void run() {
            if (self != MicService.this || state.peer == null) return;
            if (System.nanoTime() - lastFrame >= 10_000_000_000L) setPcMic(false, "stream-stalled");
            else main.postDelayed(this, 5000);
        }
    };

    static void setClean(Context c, boolean on) {
        clean = on;
        c.getSharedPreferences("lx04", MODE_PRIVATE).edit().putBoolean("clean", on).apply();
    }

    @Override public void onCreate() {
        super.onCreate();
        main = new Handler(Looper.getMainLooper());
        try {
            NotificationManager nm = getSystemService(NotificationManager.class);
            NotificationChannel channel = new NotificationChannel("mic", "麦克风", NotificationManager.IMPORTANCE_LOW);
            channel.setSound(null, null);
            channel.setShowBadge(false);
            nm.createNotificationChannel(channel);
            startForeground(1, new Notification.Builder(this, "mic").setOngoing(true).setOnlyAlertOnce(true)
                    .setSmallIcon(R.drawable.mic).setContentTitle("LX04 麦克风").build());
        } catch (RuntimeException e) {
            Log.e(TAG, "foreground service unavailable", e);
            stopSelf();
            return;
        }
        cues = new CuePlayer(this);
        self = this;
        close(switching);
        state.restored = false;
        controlReady = false;
        guarded = false;
        acquireWifiLocks();
        IntentFilter f = new IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED);
        f.addAction("android.bluetooth.a2dp-sink.profile.action.CONNECTION_STATE_CHANGED");
        f.addAction(CALL_AUDIO);
        f.addAction(CALL_LINK);
        f.addAction(BluetoothAdapter.ACTION_STATE_CHANGED);
        f.addAction(Intent.ACTION_SCREEN_OFF);
        try {
            registerReceiver(events, f);
            registered = true;
        } catch (RuntimeException e) {
            Log.w(TAG, "bluetooth events unavailable", e);
        }
        clean = getSharedPreferences("lx04", MODE_PRIVATE).getBoolean("clean", true);
        if (bluetooth != null) {
            try {
                bluetooth.getProfileProxy(this, new BluetoothProfile.ServiceListener() {
                    @Override public void onServiceConnected(int profile, BluetoothProfile proxy) {
                        if (self != MicService.this) {
                            bluetooth.closeProfileProxy(profile, proxy);
                            return;
                        }
                        headset = proxy;
                        refreshCall();
                    }
                    @Override public void onServiceDisconnected(int profile) {
                        headset = null;
                        if (self == MicService.this) refreshCall();
                    }
                }, HEADSET_CLIENT);
            } catch (RuntimeException e) {
                Log.w(TAG, "headset client unavailable", e);
            }
            try {
                bluetooth.getProfileProxy(this, new BluetoothProfile.ServiceListener() {
                    @Override public void onServiceConnected(int profile, BluetoothProfile proxy) {
                        if (self == MicService.this) sink = proxy;
                        else bluetooth.closeProfileProxy(A2DP_SINK, proxy);
                    }
                    @Override public void onServiceDisconnected(int profile) { sink = null; }
                }, A2DP_SINK);
            } catch (RuntimeException e) {
                Log.w(TAG, "A2DP sink unavailable", e);
            }
            serverThread = new Thread(this::serve, "mic-server");
            serverThread.start();
        }
        refreshCall();
        keeperThread = new Thread(this::keep, "keeper");
        meterThread = new Thread(this::meterPlayback, "play-meter");
        controlThread = new Thread(this::serveControl, "mic-control");
        keeperThread.start();
        meterThread.start();
        controlThread.start();
        restore("startup");
    }

    @Override public int onStartCommand(Intent intent, int flags, int id) {
        if (self != this) return START_NOT_STICKY;
        if (intent != null) {
            String action = intent.getAction();
            if (ACTION_MIC_ON.equals(action)) setPcMic(true, "broadcast");
            else if (ACTION_MIC_OFF.equals(action)) setPcMic(false, "broadcast");
        }
        return START_STICKY;
    }

    @Override public void onDestroy() {
        if (self != this) { super.onDestroy(); return; }
        self = null;
        state.request(false);
        close(switching);
        cancelCapture();
        int gen = state.generation;
        state.call = MicState.Call.UNKNOWN;
        cues.close();
        if (monitorThread != null) monitorThread.interrupt();
        controlReady = false;
        closeSocket(controlSocket);
        controlSocket = null;
        if (controlThread != null) controlThread.interrupt();
        releaseWifiLocks();
        main.removeCallbacksAndMessages(null);
        if (registered) {
            try { unregisterReceiver(events); } catch (RuntimeException e) { Log.w(TAG, "unregister", e); }
        }
        Overlay.hideNow();
        player = null;
        if (headset != null) {
            try { bluetooth.closeProfileProxy(HEADSET_CLIENT, headset); }
            catch (RuntimeException e) { Log.w(TAG, "headset client", e); }
            headset = null;
        }
        endPairing();
        BluetoothProfile proxy = sink;
        sink = null;
        if (proxy != null) {
            try { bluetooth.closeProfileProxy(A2DP_SINK, proxy); } catch (RuntimeException e) { Log.w(TAG, "A2DP", e); }
        }
        if (serverThread != null) serverThread.interrupt();
        keeperThread.interrupt();
        meterThread.interrupt();
        disconnect();
        Tinycap loop = playCapture;
        if (loop != null) loop.cancel();
        restoreAfterDestroy(gen, 3);
        super.onDestroy();
    }

    private void restoreAfterDestroy(int gen, int retries) {
        io.execute(() -> {
            boolean running = false;
            synchronized (AUDIO_LOCK) {
                if (self != null || gen != state.generation) return; // successor owns recovery
                try {
                    stopMic();
                    running = switchVpm(true, () -> self == null && gen == state.generation);
                } catch (IOException e) {
                    Log.w(TAG, "restore on destroy", e);
                }
            }
            boolean ok = running;
            main.post(() -> {
                if (self != null || gen != state.generation) return;
                if (state.release(gen)) MicStatusProvider.changed(this);
                if (!ok && retries > 0) main.postDelayed(() -> restoreAfterDestroy(gen, retries - 1), 5000);
            });
        });
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    /** Broadcasts, timeouts and link events are serialized on the main looper. */
    private void setPcMic(boolean on, String reason) {
        if (self != this) return;
        if (!state.request(on)) {
            if (!on) {
                disconnect(); // cancel even an early socket waiting for the first ON
                if (state.held && !restoring) restore("repeat-off");
            }
            return;
        }
        close(switching);
        cancelCapture();
        int gen = state.generation;
        Log.i(TAG, "pc mic " + (on ? "on" : "off") + " reason=" + reason);
        logState("mic-request");
        main.removeCallbacks(retryRestore);
        main.removeCallbacks(checkStream);
        if (noPeerTimeout != null) main.removeCallbacks(noPeerTimeout);
        restoring = false;
        if (monitorThread != null) monitorThread.interrupt();
        if (!on) {
            main.removeCallbacks(pollCall);
            cues.edge(false);
            Overlay.hideNow();
            disconnect();
            restore(reason);
            return;
        }
        MicStatusProvider.changed(this);
        refreshCall();
        noPeerTimeout = () -> {
            if (state.waiting(gen)) setPcMic(false, "no-peer");
        };
        main.postDelayed(noPeerTimeout, MicState.PEER_TIMEOUT_MS);
        monitorThread = new Thread(() -> monitor(gen), "mic-monitor");
        monitorThread.start();
        prepare(gen);
    }

    // Only called from the serial switch worker. Publish the socket before checking cancellation.
    private static boolean switchVpm(boolean running, BooleanSupplier current) throws IOException {
        long deadline = System.nanoTime() + 6_000_000_000L;
        return MicState.ensure(running, current, cmd -> {
            try (Adb adb = new Adb()) {
                switching = adb;
                int left = (int) ((deadline - System.nanoTime()) / 1_000_000);
                if (!current.getAsBoolean() || left <= 0) throw new IOException("switch cancelled or timed out");
                return adb.execute(cmd, Math.min(2500, left));
            } finally {
                switching = null;
            }
        });
    }

    private void prepare(int gen) {
        boolean recheck = state.ready;
        state.suspend();
        if (recheck) pauseCapture();
        io.execute(() -> {
            synchronized (AUDIO_LOCK) {
                try {
                    if (!active(gen)) return;
                    stopMic();
                    if (!switchVpm(false, () -> active(gen))) return;
                    main.post(() -> {
                        if (!active(gen)) return;
                        state.ready = true;
                        if (!recheck) cues.edge(true);
                        logState("ready");
                    });
                } catch (IOException e) {
                    Log.w(TAG, "stop mivpm", e);
                    main.post(() -> {
                        if (active(gen)) setPcMic(false, "stop-mivpm-failed");
                    });
                }
            }
        });
    }

    // Only during PC use. Never put dumpsys or a root round trip on a UI or capture thread.
    private void monitor(int gen) {
        while (active(gen)) {
            String focus = "";
            try {
                focus = Adb.run("dumpsys window windows 2>/dev/null | grep -E 'mCurrentFocus=|mFocusedApp=' | head -2");
            } catch (IOException e) { Log.w(TAG, "window state unavailable", e); }
            final String window = focus;
            main.post(() -> {
                if (active(gen)) Overlay.refresh(this, window);
            });
            if (active(gen) && state.ready) {
                try {
                    String status = Adb.run("getprop init.svc.mivpm");
                    if ("running".equals(status) || "restarting".equals(status)) {
                        main.post(() -> {
                            if (active(gen) && state.ready) prepare(gen);
                        });
                    }
                } catch (IOException e) { Log.w(TAG, "mivpm monitor", e); }
            }
            sleep(2200);
        }
    }

    private boolean active(int gen) { return self == this && state.active(gen); }

    private void logState(String event) {
        MicState.Phase phase = state.phase();
        MicState.Call call = state.call;
        if (phase != lastPhase || call != lastCall) {
            lastPhase = phase;
            lastCall = call;
            Log.i(TAG, "state event=" + event + " phase=" + phase.name().toLowerCase(java.util.Locale.ROOT)
                    + " call=" + call.name().toLowerCase(java.util.Locale.ROOT));
        }
    }

    private void restore(String reason) {
        if (self != this || state.on || restoring) return;
        restoring = true;
        main.removeCallbacks(retryRestore);
        int gen = state.generation;
        io.execute(() -> {
            synchronized (AUDIO_LOCK) {
                // A rapid OFF -> ON still has to release the previous tinycap.
                boolean ok;
                try {
                    if (self != this || gen != state.generation) return;
                    stopMic();
                    ok = switchVpm(true, () -> self == this && gen == state.generation);
                } catch (IOException e) {
                    Log.w(TAG, "start mivpm (" + reason + ")", e);
                    ok = false;
                }
                final boolean running = ok;
                main.post(() -> {
                    if (self != this || gen != state.generation) return;
                    restoring = false;
                    state.restored = running;
                    // Only a confirmed capture exit permits release, even if init still needs a retry.
                    if (state.release(gen)) MicStatusProvider.changed(this);
                    if (!running) main.postDelayed(retryRestore, 5000);
                    else Log.i(TAG, "mivpm running (" + reason + ")");
                });
            }
        });
    }

    private void disconnect() {
        Closeable pc = links.cancel();
        close(clockRequest);
        if (pc != null) disconnects.execute(() -> close(pc));
    }

    // Interrupt a blocked connect/read without waiting for AUDIO_LOCK or the switch queue.
    private void cancelCapture() {
        Tinycap capture = micCapture;
        if (capture != null) capture.cancel();
    }

    private void pauseCapture() {
        Tinycap capture = micCapture;
        if (capture == null) return;
        capture.cancel();
        io.execute(() -> {
            synchronized (AUDIO_LOCK) {
                if (micCapture != capture) return;
                try { stopMic(); } catch (IOException e) { Log.w(TAG, "pause cleanup", e); }
            }
        });
    }

    private static void close(Closeable resource) {
        if (resource == null) return;
        try { resource.close(); } catch (IOException e) { Log.w(TAG, "close", e); }
    }

    /** netd can flush the rules. Keep the saved PC when no unique live peer is identifiable. */
    private void secure() {
        String old = prefs().getString(TRUSTED_KEY, null);
        String ip = old;
        try {
            String found = Net.adbPeer(Adb.run("cat /proc/net/tcp /proc/net/tcp6 2>/dev/null"));
            if (found != null && !found.equals(old)) {
                ip = found;
                prefs().edit().putString(TRUSTED_KEY, ip).apply();
                Log.i(TAG, "trusted PC learned");
            }
        } catch (IOException e) {
            Log.w(TAG, "learn pc", e);
        }
        String command = Net.firewall(ip, old);
        try {
            boolean ok = command != null && "yes".equals(Adb.run(command));
            if (self != this) return;
            if (ok != guarded) Log.w(TAG, "ADB guard changed=" + ok);
            guarded = ok;
        } catch (IOException e) {
            guarded = false;
            Log.w(TAG, "guard", e);
        }
    }

    private void acquireWifiLocks() {
        WifiManager wifi = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        if (wifi == null) return;
        try {
            wifiLock = wifi.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "lx04-mic-wifi");
            wifiLock.setReferenceCounted(false);
            wifiLock.acquire();
            multicastLock = wifi.createMulticastLock("lx04-mic-broadcast");
            multicastLock.setReferenceCounted(false);
            multicastLock.acquire();
        } catch (RuntimeException e) {
            Log.w(TAG, "wifi locks", e);
        }
    }

    private void releaseWifiLocks() {
        try {
            if (multicastLock != null && multicastLock.isHeld()) multicastLock.release();
        } catch (RuntimeException e) { Log.w(TAG, "multicast unlock", e); }
        try {
            if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
        } catch (RuntimeException e) { Log.w(TAG, "wifi unlock", e); }
        multicastLock = null;
        wifiLock = null;
    }

    /** Receives authenticated MIC_ON / MIC_OFF / PING UDP broadcasts without knowing the PC's IP. */
    private void serveControl() {
        while (self == this) {
            DatagramSocket socket = null;
            try {
                socket = new DatagramSocket(null);
                socket.setReuseAddress(false);
                socket.setBroadcast(true);
                socket.bind(new InetSocketAddress(BroadcastControl.PORT));
                controlSocket = socket;
                if (self != this) return;
                controlReady = true;
                Log.i(TAG, "udp control listening on " + BroadcastControl.PORT);
                byte[] buffer = new byte[128];
                while (self == this) {
                    DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
                    socket.receive(packet);
                    handleControl(socket, packet);
                }
            } catch (SocketException | RuntimeException e) {
                if (self == this) Log.w(TAG, "control socket", e);
            } catch (IOException e) {
                if (self == this) Log.w(TAG, "control receive", e);
            } finally {
                if (self == this) controlReady = false;
                if (controlSocket == socket) controlSocket = null;
                closeSocket(socket);
            }
            if (self == this) sleep(3000);
        }
    }

    private void handleControl(DatagramSocket socket, DatagramPacket packet) {
        int action = BroadcastControl.action(packet.getData(), packet.getLength());
        if (action == 0) return;
        int seq = BroadcastControl.seq(packet.getData());
        byte[] nonce = BroadcastControl.nonce(packet.getData());
        boolean duplicate;
        synchronized (seenNonces) {
            duplicate = !seenNonces.add(BroadcastControl.nonceKey(nonce));
            if (!duplicate && seenNonces.size() > 128) {
                Iterator<String> oldest = seenNonces.iterator();
                if (oldest.hasNext()) {
                    oldest.next();
                    oldest.remove();
                }
            }
        }
        if (!duplicate && (action == BroadcastControl.ACTION_ON || action == BroadcastControl.ACTION_OFF)) {
            final boolean on = action == BroadcastControl.ACTION_ON;
            main.post(() -> setPcMic(on, "udp-broadcast"));
        }
        byte[] reply = BroadcastControl.ack(action, seq, nonce, 0);
        if (reply != null) {
            try {
                socket.send(new DatagramPacket(reply, reply.length, packet.getAddress(), packet.getPort()));
            } catch (IOException e) {
                Log.w(TAG, "udp ack", e);
            }
        }
    }

    private static void closeSocket(DatagramSocket socket) {
        if (socket == null) return;
        try { socket.close(); } catch (RuntimeException e) { Log.w(TAG, "close socket", e); }
    }

    private void serve() {
        while (self == this) {
            int token = links.epoch();
            try (BluetoothServerSocket server = (BluetoothServerSocket) BluetoothAdapter.class
                    .getMethod("listenUsingRfcommOn", int.class).invoke(bluetooth, CHANNEL)) {
                if (!links.register(token, server) || self != this) continue;
                try (BluetoothSocket pc = server.accept()) {
                    if (!links.register(token, pc) || self != this) continue;
                    server.close();
                    Log.i(TAG, "RFCOMM accepted");
                    // The PC can connect just after the UDP ACK, before the main looper runs ON.
                    for (int i = 0; i < 20 && self == this && !state.on && token == links.epoch(); i++) sleep(15);
                    int gen = state.generation;
                    if (token != links.epoch()) continue;
                    // Android can silently accept a temporary "just works" pairing.
                    if (pc.getRemoteDevice().getBondState() != BluetoothDevice.BOND_BONDED)
                        Log.w(TAG, "RFCOMM refused unpaired peer");
                    else if (active(gen)) {
                        try {
                            stream(pc, gen);
                        } finally {
                            main.post(() -> {
                                if (active(gen)) setPcMic(false, "link-lost");
                            });
                        }
                    }
                }
            } catch (Exception e) {
                if (self == this && token == links.epoch()) Log.w(TAG, "server", e);
            } finally {
                links.register(token, null);
            }
            if (self == this && token == links.epoch()) sleep(1000);
        }
    }

    /** The PC opens with its UTC time as a big-endian long; everything after that is IMA ADPCM to the PC. */
    private void stream(BluetoothSocket pc, int gen) throws IOException {
        Timer limit = new Timer(true); // a silent peer must not hold the only slot
        limit.schedule(new TimerTask() {
            @Override public void run() { MicService.close(pc); }
        }, 5000);
        long now;
        try {
            now = new DataInputStream(pc.getInputStream()).readLong();
        } finally {
            limit.cancel();
        }
        if (!active(gen)) return;
        String peerLabel = label(pc.getRemoteDevice());
        lastFrame = System.nanoTime();
        main.post(() -> {
            if (!active(gen)) return;
            refreshCall();
            state.peer = peerLabel;
            main.removeCallbacks(noPeerTimeout);
            main.postDelayed(checkStream, 5000);
        });
        Log.i(TAG, "RFCOMM stream connected");
        clock.execute(() -> syncClock(now, gen, pc));
        Adpcm out = new Adpcm(pc.getOutputStream());
        while (active(gen)) {
            if (listening(gen)) capture(out, gen);
            else silence(out, gen);
        }
    }

    private void syncClock(long now, int gen, BluetoothSocket pc) {
        BooleanSupplier current = () -> active(gen) && pc.isConnected();
        String error = MicState.syncClock(now, System::currentTimeMillis, current, cmd -> {
            try (Adb adb = new Adb()) {
                clockRequest = adb;
                if (!current.getAsBoolean()) throw new IOException("session ended");
                return adb.execute(cmd, 2000);
            } finally {
                clockRequest = null;
            }
        });
        main.post(() -> {
            if (active(gen)) state.clockError = error;
        });
    }

    /** Keeps the link alive with silence until mivpm is stopped and tinycap starts, or the PC leaves. */
    private void silence(Adpcm out, int gen) throws IOException {
        for (long next = System.nanoTime(); active(gen) && !listening(gen); next += 20_000_000) {
            for (int i = 0; i < RATE / 50; i++) out.write(0);
            lastFrame = System.nanoTime();
            sleep(Math.max(0, (next - System.nanoTime()) / 1_000_000));
        }
    }

    private void capture(Adpcm out, int gen) throws IOException {
        Tinycap capture = new Tinycap();
        try {
            synchronized (AUDIO_LOCK) {
                if (!listening(gen)) return;
                stopMic();
                micCapture = capture;
                if (!listening(gen)) return;
                capture.start(CAPTURE);
            }
            if (!listening(gen)) return;
            Log.i(TAG, "capture start");
            readFully(capture.in, new byte[48000]); // discard about 500 ms of ADC startup pop
            pump(capture.in, out, gen);
        } catch (IOException e) {
            if (listening(gen) && !capture.closed) throw e;
        } finally {
            synchronized (AUDIO_LOCK) {
                if (micCapture == capture) stopMic();
            }
        }
    }

    // AUDIO_LOCK protects the handle through partial startup, retries and cross-instance cleanup.
    private static void stopMic() throws IOException {
        if (micCapture == null) return;
        try {
            Log.i(TAG, "capture stop");
            micCapture.close();
            micCapture = null;
            state.cleanupFailed = false;
        } catch (IOException e) {
            state.cleanupFailed = true;
            throw e;
        }
    }

    /** One tinycap process; closing it ends that process and no other. */
    private static final class Tinycap implements Closeable {
        final Adb in = new Adb();
        private MicState.CaptureProcess process;
        private volatile boolean closed;

        void start(String command) throws IOException {
            ScheduledFuture<?> limit = in.timeout(4000);
            try {
                in.open(MicState.CaptureProcess.HANDSHAKE + command);
                process = new MicState.CaptureProcess(line());
                in.startCapture();
                if (!line().startsWith("Capturing")) throw new IOException("tinycap did not start");
            } finally {
                limit.cancel(false);
            }
        }

        private String line() throws IOException {
            StringBuilder text = new StringBuilder();
            for (int c; (c = in.read()) != '\n'; text.append((char) c))
                if (c < 0 || text.length() > 200) throw new IOException("unexpected output: " + text);
            return text.toString().trim();
        }

        void cancel() {
            closed = true;
            MicService.close(in);
        }

        @Override public synchronized void close() throws IOException {
            closed = true;
            try {
                in.close();
            } finally {
                if (process != null) process.stop(cmd -> {
                    try (Adb check = new Adb()) { return check.execute(cmd, 2500); }
                });
            }
        }
    }

    private boolean wantPlayback() { return self == this && player != null && (visible || echo != null); }

    private void meterPlayback() {
        byte[] raw = new byte[960 * 4];
        float[] x = new float[960], y = new float[320];
        Dsp.Down down = new Dsp.Down(x.length);
        while (self == this) {
            if (wantPlayback()) {
                try (Tinycap loop = new Tinycap()) {
                    playCapture = loop;
                    loop.start(LOOPBACK);
                    while (wantPlayback()) {
                        readFully(loop.in, raw);
                        for (int i = 0; i < x.length; i++)
                            x[i] = ((short) (raw[4 * i] & 255 | raw[4 * i + 1] << 8)
                                    + (short) (raw[4 * i + 2] & 255 | raw[4 * i + 3] << 8)) / 65536f;
                        play.add(x);
                        Echo e = echo;
                        if (e != null) {
                            down.run(x, y);
                            e.reference(y);
                        }
                    }
                } catch (IOException e) {
                    if (self == this) Log.w(TAG, "play meter", e);
                } finally {
                    playCapture = null;
                }
            }
            sleep(1000);
        }
    }

    private static void readFully(InputStream in, byte[] b) throws IOException {
        for (int n, got = 0; got < b.length; got += n)
            if ((n = in.read(b, got, b.length - got)) < 0) throw new IOException("tinycap stopped");
    }

    private void pump(InputStream in, Adpcm out, int gen) throws IOException {
        byte[] raw = new byte[960 * 2];
        float[] x = new float[960], y = new float[320];
        Dsp.Down down = new Dsp.Down(x.length);
        boolean first = true;
        try {
            while (listening(gen)) {
                readFully(in, raw);
                if (!listening(gen)) break;
                for (int i = 0; i < x.length; i++) x[i] = (short) (raw[2 * i] & 255 | raw[2 * i + 1] << 8) / 32768f;
                down.run(x, y);
                if (clean != (echo != null)) echo = clean ? new Echo() : null;
                if (echo != null) echo.process(y);
                if (!listening(gen)) break;
                for (int k = 0; k < y.length; k++) {
                    int v = Math.max(-32768, Math.min(32767, Math.round(y[k] * GAIN * 32768)));
                    out.write(v);
                    y[k] = v / 32768f;
                }
                lastFrame = System.nanoTime();
                mic.add(y);
                if (first) {
                    first = false;
                    main.post(() -> {
                        if (listening(gen)) {
                            state.capturing = true;
                            logState("first-frame");
                        }
                    });
                }
            }
        } finally {
            main.post(() -> { if (active(gen)) state.capturing = false; });
            echo = null;
        }
    }

    private void keep() {
        while (self == this) {
            try {
                synchronized (FIREWALL_LOCK) {
                    if (self != this) return;
                    secure();
                }
            } catch (Exception e) {
                guarded = false;
                Log.w(TAG, "guard", e);
            }
            if (self != this) return;
            try {
                restoreScan();
                reconnect();
            } catch (Exception e) {
                Log.w(TAG, "keeper", e);
            }
            rest();
        }
    }

    /** Plays from this device from now on, and reconnects to it alone. The speaker accepts one at a time. */
    static void use(BluetoothDevice d) {
        MicService s = self;
        if (s == null) return;
        s.prefs().edit().putString("source", d.getAddress()).apply();
        s.endPairing();
        s.wake();
    }

    /** Makes the speaker discoverable; whatever pairs next becomes the playback source. */
    static void pair() {
        MicService s = self;
        if (s == null) return;
        synchronized (s) {
            if (!s.scan(BluetoothAdapter.SCAN_MODE_CONNECTABLE_DISCOVERABLE)) return;
            s.discoverable = true;
            if (s.pairTimeout != null) s.main.removeCallbacks(s.pairTimeout);
            long deadline = s.pairing.begin(System.nanoTime(), PAIRING_SECONDS * 1_000_000_000L);
            s.pairTimeout = () -> {
                if (self == s && s.pairing.finish(deadline)) s.endPairing();
            };
            s.main.postDelayed(s.pairTimeout, PAIRING_SECONDS * 1000L);
        }
    }

    private synchronized void endPairing() {
        if (pairTimeout != null) main.removeCallbacks(pairTimeout);
        pairTimeout = null;
        pairing.cancel();
        restoreScan();
    }

    private synchronized void restoreScan() {
        if (bluetooth == null || !discoverable || pairing.active(System.nanoTime())) return;
        discoverable = !scan(BluetoothAdapter.SCAN_MODE_CONNECTABLE);
        if (discoverable) Log.w(TAG, "could not end discoverability");
    }

    /** Android 8.1 stores the duration but never acts on it. */
    private boolean scan(int mode) {
        try {
            return (boolean) BluetoothAdapter.class.getMethod("setScanMode", int.class, int.class).invoke(bluetooth, mode, PAIRING_SECONDS);
        } catch (ReflectiveOperationException | RuntimeException e) {
            Log.w(TAG, "scan mode", e);
            return false;
        }
    }

    static String label(BluetoothDevice d) {
        String name = d.getName();
        return name == null || name.isEmpty() ? d.getAddress() : name;
    }

    /** During a hands-free call the phone needs the microphone, and only one reader can hold it. */
    private boolean listening(int gen) { return self == this && state.listening(gen); }

    private MicState.Call readCall() {
        try {
            AudioManager audio = getSystemService(AudioManager.class);
            if (audio == null || bluetooth == null) return MicState.Call.UNKNOWN;
            boolean modeCall = MicState.deviceCallMode(audio.getMode());
            int linkState = bluetooth.getProfileConnectionState(HEADSET_CLIENT);
            List<BluetoothDevice> devices = headset == null ? null : headset.getConnectedDevices();
            if (devices == null || devices.isEmpty())
                return MicState.callSnapshot(modeCall,
                        linkState == BluetoothProfile.STATE_DISCONNECTED ? 0 : -1);
            int snapshot = 0;
            for (BluetoothDevice d : devices) {
                int audioState = (int) headset.getClass().getMethod("getAudioState", BluetoothDevice.class)
                        .invoke(headset, d);
                if (audioState > 0) return MicState.callSnapshot(modeCall, audioState);
                if (audioState < 0) snapshot = -1;
            }
            return MicState.callSnapshot(modeCall, snapshot);
        } catch (ReflectiveOperationException | RuntimeException e) {
            if (callRetries == 0) Log.w(TAG, "call state unavailable", e);
            return MicState.Call.UNKNOWN;
        }
    }

    private void refreshCall() {
        if (self != this) return;
        updateCall(readCall());
    }

    private void updateCall(MicState.Call call) {
        main.removeCallbacks(pollCall);
        if (state.call != call) {
            state.call = call;
            logState("call-update");
            if (call != MicState.Call.IDLE) {
                cues.silence();
                state.capturing = false;
                pauseCapture();
            }
        }
        if (call != MicState.Call.UNKNOWN) callRetries = 0;
        // A missed broadcast or failed registration must not leave a stale idle snapshot.
        if (state.on) {
            long delay = call == MicState.Call.UNKNOWN && callRetries++ < 3 ? 400 : 1000;
            main.postDelayed(pollCall, delay);
        }
    }

    static boolean pairing() {
        MicService s = self;
        return s != null && s.pairing.active(System.nanoTime());
    }

    private final BroadcastReceiver events = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            if (self != MicService.this || i == null) return;
            if (Intent.ACTION_SCREEN_OFF.equals(i.getAction())) {
                Overlay.hideNow();
                return;
            }
            BluetoothDevice d;
            try {
                d = i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
            } catch (RuntimeException invalid) {
                Log.w(TAG, "invalid Bluetooth event", invalid);
                return;
            }
            if (d == null && !BluetoothAdapter.ACTION_STATE_CHANGED.equals(i.getAction())) return;
            if (BluetoothDevice.ACTION_BOND_STATE_CHANGED.equals(i.getAction())) {
                if (i.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, 0) == BluetoothDevice.BOND_BONDED && pairing()) use(d);
            } else if (BluetoothAdapter.ACTION_STATE_CHANGED.equals(i.getAction())) {
                player = null; // no disconnect events arrive when Bluetooth goes down
                updateCall(MicState.Call.UNKNOWN);
                if (i.getIntExtra(BluetoothAdapter.EXTRA_STATE, 0) == BluetoothAdapter.STATE_OFF && state.on)
                    setPcMic(false, "bluetooth-off");
                else refreshCall();
            } else if (CALL_AUDIO.equals(i.getAction()) || CALL_LINK.equals(i.getAction())) {
                if (CALL_AUDIO.equals(i.getAction()) && i.getIntExtra(BluetoothProfile.EXTRA_STATE, 0) > 0)
                    updateCall(MicState.Call.ACTIVE);
                else refreshCall();
            } else {
                int state = i.getIntExtra(BluetoothProfile.EXTRA_STATE, 0);
                if (state == BluetoothProfile.STATE_CONNECTED) player = d;
                else if (state == BluetoothProfile.STATE_DISCONNECTED && d.equals(player)) player = null;
                if (d.equals(player) && prefs().getString("source", null) == null)
                    prefs().edit().putString("source", d.getAddress()).apply();
                Log.i(TAG, "playback state=" + state);
            }
        }
    };

    private void reconnect() throws Exception {
        BluetoothProfile p = sink;
        String source = prefs().getString("source", null);
        if (p == null || !bluetooth.isEnabled()) return;
        List<BluetoothDevice> connected = p.getConnectedDevices();
        BluetoothDevice current = connected.isEmpty() ? null : connected.get(0);
        if (self != this) return;
        player = current;
        if (source == null || pairing() || current != null && current.getAddress().equals(source)) return;
        BluetoothDevice wanted = bluetooth.getRemoteDevice(source);
        if (wanted.getBondState() != BluetoothDevice.BOND_BONDED) return;
        if (current != null) {
            p.getClass().getMethod("disconnect", BluetoothDevice.class).invoke(p, current);
            sleep(2000);
            if (self != this) return;
        }
        p.getClass().getMethod("connect", BluetoothDevice.class).invoke(p, wanted);
    }

    private SharedPreferences prefs() { return getSharedPreferences("lx04", MODE_PRIVATE); }

    private synchronized void wake() {
        woken = true;
        notifyAll();
    }

    private synchronized void rest() {
        try {
            if (self == this && !woken) wait(20000);
        } catch (InterruptedException ignored) { }
        woken = false;
    }

    private static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) { }
    }
}
