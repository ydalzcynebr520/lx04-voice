package com.lx04.ai;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.SocketTimeoutException;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** End-to-end limit, including retries, slow streaming reads, UI waits and root queue time. */
final class TimedWork {
    private static final ThreadPoolExecutor WORKERS = new ThreadPoolExecutor(
            0, 6, 30, TimeUnit.SECONDS, new SynchronousQueue<>(), r -> {
                Thread t = new Thread(r, "daai-tool");
                t.setDaemon(true);
                return t;
            });

    private TimedWork() {}

    static void check() throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("操作已取消");
    }

    static <T> T run(long timeoutMs, Callable<T> task) throws Exception {
        check();
        Future<T> future;
        try {
            future = WORKERS.submit(task);
        } catch (RejectedExecutionException e) {
            throw new IOException("工具繁忙，请稍后再试");
        }
        try {
            return future.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            throw new SocketTimeoutException("操作超时，未确认执行结果");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("操作已取消");
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof Exception) throw (Exception) cause;
            throw new IOException("工具执行异常", cause);
        } finally {
            future.cancel(true);
        }
    }
}
