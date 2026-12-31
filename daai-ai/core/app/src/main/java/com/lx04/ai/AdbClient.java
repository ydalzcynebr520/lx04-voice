package com.lx04.ai;

import android.util.Log;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Minimal ADB-over-TCP client. It speaks just enough of the ADB protocol
 * (CNXN / OPEN shell: / OKAY / WRTE / CLSE) to execute commands through the
 * device's local root adbd at 127.0.0.1:5555. No RSA AUTH support on purpose:
 * this device's adbd exposes a root shell without authentication.
 */
public class AdbClient {
    private static final String TAG = "LX04Root";

    public static final int A_CNXN = 0x4e584e43;
    public static final int A_AUTH = 0x48555441;
    public static final int A_OPEN = 0x4e45504f;
    public static final int A_OKAY = 0x59414b4f;
    // Values are the little-endian uint32 read from the wire (NOT the ASCII big-endian literal):
    // "CLSE" bytes 43 4c 53 45 -> 0x45534c43, "WRTE" bytes 57 52 54 45 -> 0x45545257.
    public static final int A_CLSE = 0x45534c43;
    public static final int A_WRTE = 0x45545257;

    private static final int MAXDATA = 4096;
    private static final boolean DEBUG = false;
    private static final byte[] EMPTY = new byte[0];

    private final String host;
    private final int port;
    private Socket socket;
    private DataInputStream in;
    private OutputStream out;
    private Thread readerThread;
    private volatile boolean connected = false;
    private volatile boolean closing = false;
    private volatile String failReason = null;
    private final CountDownLatch cnxnLatch = new CountDownLatch(1);
    private final Object writeLock = new Object();
    private final AtomicInteger nextId = new AtomicInteger(1);
    private final Map<Integer, ShellStream> streams = new ConcurrentHashMap<>();

    public AdbClient(String host, int port) {
        this.host = host;
        this.port = port;
    }

    // ------------------------------------------------------------ connect / close
    public void connect() throws IOException {
        Socket s = new Socket();
        try {
            s.connect(new InetSocketAddress(host, port), 4000);
            s.setTcpNoDelay(true);
            s.setKeepAlive(true);
        } catch (IOException e) {
            try { s.close(); } catch (IOException ignored) {}
            throw new IOException("无法连接本机 adbd " + host + ":" + port + " - " + e.getMessage());
        }
        socket = s;
        in = new DataInputStream(new BufferedInputStream(s.getInputStream()));
        out = s.getOutputStream();
        readerThread = new Thread(this::readLoop, "lx04-adb-reader");
        readerThread.setDaemon(true);
        readerThread.start();
        try {
            // ADB protocol version 0x01000001 (modern host banner). The data_check field
            // is a plain byte sum, NOT a CRC32: adbd closes the socket when it does not
            // match. Verified on LX04's adbd 8.1.0.
            writeMessage(A_CNXN, 0x01000001, MAXDATA, "host::\0".getBytes(StandardCharsets.UTF_8));
            if (!cnxnLatch.await(5000, TimeUnit.MILLISECONDS)) {
                throw new IOException("ADB 握手超时（adbd 无响应）");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            close();
            throw new IOException("ADB 握手被中断");
        } catch (IOException e) {
            close();
            throw e;
        }
        if (!connected) {
            String reason = failReason != null ? failReason : "ADB 握手失败";
            close();
            throw new IOException(reason);
        }
        Log.i(TAG, "ADB connected " + host + ":" + port);
    }

    public boolean isConnected() {
        return connected;
    }

    public String getFailReason() {
        return failReason;
    }

    public void close() {
        closing = true;
        connected = false;
        try {
            if (socket != null) socket.close();
        } catch (IOException ignored) {}
        List<ShellStream> copy = new ArrayList<>(streams.values());
        streams.clear();
        for (ShellStream st : copy) {
            st.onClose();
        }
        cnxnLatch.countDown();
    }

    // ------------------------------------------------------------ protocol read loop
    private int readIntLE() throws IOException {
        int b0 = in.read();
        int b1 = in.read();
        int b2 = in.read();
        int b3 = in.read();
        if ((b0 | b1 | b2 | b3) < 0) throw new IOException("EOF");
        return b0 | (b1 << 8) | (b2 << 16) | (b3 << 24);
    }

    private void readLoop() {
        try {
            while (!closing) {
                int cmd = readIntLE();
                int arg0 = readIntLE();
                int arg1 = readIntLE();
                int len = readIntLE();
                readIntLE(); // data crc32 (not validated on inbound)
                int magic = readIntLE();
                if (magic != ~cmd) throw new IOException("ADB 协议头校验失败");
                if (len < 0 || len > 8 * 1024 * 1024) throw new IOException("ADB 包长度异常: " + len);
                byte[] data = new byte[len];
                if (len > 0) in.readFully(data);
                if (DEBUG) Log.d(TAG, "ADB <- cmd=0x" + Integer.toHexString(cmd) + " a0=" + arg0 + " a1=" + arg1 + " len=" + len);

                if (cmd == A_CNXN) {
                    connected = true;
                    cnxnLatch.countDown();
                } else if (cmd == A_AUTH) {
                    failReason = "ADB 要求认证 (A_AUTH)：adbd 未处于免认证 root 模式";
                    cnxnLatch.countDown();
                    break;
                } else if (cmd == A_OKAY) {
                    ShellStream st = streams.get(arg1);
                    if (st != null) st.onOkay(arg0);
                    else writeMessage(A_CLSE, arg1, arg0, EMPTY);
                } else if (cmd == A_WRTE) {
                    ShellStream st = streams.get(arg1);
                    if (DEBUG) Log.d(TAG, "ADB WRTE stream=" + (st != null) + " keys=" + streams.keySet());
                    if (st != null) {
                        try {
                            st.onData(data);
                        } catch (Throwable t) {
                            Log.w(TAG, "shell listener error", t);
                        }
                        try {
                            writeMessage(A_OKAY, arg1, arg0, EMPTY);
                        } catch (IOException ignored) {}
                    } else {
                        try {
                            writeMessage(A_CLSE, arg1, arg0, EMPTY);
                        } catch (IOException ignored) {}
                    }
                } else if (cmd == A_CLSE) {
                    ShellStream st = streams.remove(arg1);
                    if (st != null) {
                        st.onClose();
                        try {
                            writeMessage(A_CLSE, arg1, arg0, EMPTY);
                        } catch (IOException ignored) {}
                    }
                }
                // other commands (A_STLS etc.) are ignored
            }
        } catch (Throwable t) {
            if (!closing && failReason == null) failReason = "ADB 连接断开: " + t.getMessage();
            if (!closing) Log.w(TAG, "ADB reader stopped: " + t);
        } finally {
            connected = false;
            cnxnLatch.countDown();
            List<ShellStream> copy = new ArrayList<>(streams.values());
            streams.clear();
            for (ShellStream st : copy) st.onClose();
        }
    }

    /** ADB's data_check field is a simple sum of payload bytes (uint32), not a CRC32. */
    private static int byteSum(byte[] data) {
        if (data == null) return 0;
        int sum = 0;
        for (byte b : data) sum += (b & 0xff);
        return sum;
    }

    private void writeMessage(int cmd, int arg0, int arg1, byte[] data) throws IOException {
        int len = data == null ? 0 : data.length;
        int check = byteSum(data);
        byte[] header = new byte[24];
        ByteBuffer bb = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN);
        bb.putInt(cmd).putInt(arg0).putInt(arg1).putInt(len).putInt(check).putInt(~cmd);
        synchronized (writeLock) {
            OutputStream o = out;
            if (o == null) throw new IOException("ADB 未连接");
            o.write(header);
            if (len > 0) o.write(data);
            o.flush();
        }
    }

    // ------------------------------------------------------------ streams
    public interface Listener {
        void onOutput(byte[] data, int len);
        void onClosed();
    }

    public final class ShellStream {
        final int localId;
        volatile int remoteId;
        volatile boolean remoteKnown = false;
        volatile boolean closed = false;
        final CountDownLatch opened = new CountDownLatch(1);
        final CountDownLatch closedLatch = new CountDownLatch(1);
        final Listener listener;

        ShellStream(int localId, Listener listener) {
            this.localId = localId;
            this.listener = listener;
        }

        void onOkay(int remote) {
            if (!remoteKnown) {
                remoteId = remote;
                remoteKnown = true;
            }
            opened.countDown();
        }

        void onData(byte[] data) {
            listener.onOutput(data, data.length);
        }

        void onClose() {
            boolean first;
            synchronized (this) {
                first = !closed;
                closed = true;
            }
            opened.countDown();
            closedLatch.countDown();
            if (first) {
                try { listener.onClosed(); } catch (Throwable ignored) {}
            }
        }

        public boolean isClosed() {
            return closed;
        }

        public boolean awaitClosed(long timeoutMs) {
            try {
                return closedLatch.await(timeoutMs, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }

        /** Tells adbd to close the stream (sends SIGHUP to the shell). */
        public void close() {
            if (closed) return;
            streams.remove(localId);
            boolean first;
            synchronized (this) {
                first = !closed;
                closed = true;
            }
            if (remoteKnown) {
                try { writeMessage(A_CLSE, localId, remoteId, EMPTY); } catch (IOException ignored) {}
            }
            closedLatch.countDown();
            if (first) {
                try { listener.onClosed(); } catch (Throwable ignored) {}
            }
        }
    }

    public ShellStream openShell(String command, Listener listener, long openTimeoutMs) throws IOException {
        if (!connected) throw new IOException("ADB 未连接");
        int localId = nextId.getAndIncrement();
        ShellStream st = new ShellStream(localId, listener);
        streams.put(localId, st);
        byte[] payload = ("shell:" + command + "\0").getBytes(StandardCharsets.UTF_8);
        if (DEBUG) Log.d(TAG, "ADB -> OPEN id=" + localId + " plen=" + payload.length);
        try {
            writeMessage(A_OPEN, localId, 0, payload);
            if (!st.opened.await(openTimeoutMs, TimeUnit.MILLISECONDS) || !st.remoteKnown) {
                throw new IOException("ADB shell 打开超时或被拒绝");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            st.close();
            throw new IOException("打开 ADB shell 被中断");
        } catch (IOException e) {
            st.close();
            throw e;
        }
        return st;
    }

    /** Runs a one-shot shell command and returns merged stdout/stderr text. */
    public String exec(String command, long timeoutMs) throws IOException {
        final long deadline = android.os.SystemClock.elapsedRealtime() + timeoutMs;
        final int limit = 256 * 1024;
        final ByteArrayOutputStream buf = new ByteArrayOutputStream();
        final CountDownLatch done = new CountDownLatch(1);
        ShellStream st = openShell(command, new Listener() {
            @Override public void onOutput(byte[] data, int len) {
                synchronized (buf) {
                    int room = limit - buf.size();
                    if (room > 0) buf.write(data, 0, Math.min(len, room));
                }
            }
            @Override public void onClosed() {
                done.countDown();
            }
        }, Math.min(5000L, timeoutMs));
        boolean finished;
        try {
            finished = done.await(Math.max(0L, deadline - android.os.SystemClock.elapsedRealtime()), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            finished = false;
        }
        if (!finished) {
            st.close();
        }
        String out;
        synchronized (buf) {
            out = new String(buf.toByteArray(), StandardCharsets.UTF_8);
        }
        if (!finished) out += "\n[adb exec timeout after " + timeoutMs + "ms]";
        return out;
    }
}
