package com.lx04.mic;

import java.io.IOException;
import java.net.Socket;
import java.net.SocketAddress;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Desktop only. The synthetic socket never opens a network connection. */
public class AdbTest {
    private static final class Blocked extends Socket {
        final CountDownLatch started = new CountDownLatch(1), closed = new CountDownLatch(1);

        @Override public void connect(SocketAddress address, int timeout) throws IOException {
            started.countDown();
            try {
                closed.await(4, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
            throw new IOException("closed");
        }

        @Override public void close() { closed.countDown(); }
    }

    public static void main(String[] args) throws Exception {
        for (boolean cancel : new boolean[]{true, false}) {
            Blocked socket = new Blocked();
            Adb adb = new Adb(socket);
            Thread worker = new Thread(() -> {
                try { adb.execute("unused", cancel ? 5000 : 100); }
                catch (IOException expected) { }
            });
            worker.setDaemon(true);
            worker.start();
            if (!socket.started.await(1, TimeUnit.SECONDS)) throw new AssertionError("not started");
            if (cancel) adb.close();
            worker.join(1500);
            if (worker.isAlive()) throw new AssertionError(cancel ? "blocked cancellation" : "deadline missed");
        }
        System.out.println("adb: cancellation and deadline ok");
    }
}
