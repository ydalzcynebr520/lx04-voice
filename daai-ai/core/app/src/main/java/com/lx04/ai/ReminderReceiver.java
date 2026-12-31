package com.lx04.ai;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.media.AudioManager;
import android.media.ToneGenerator;
import android.os.PowerManager;
import android.os.SystemClock;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Fires a persisted Reminder: wakes screen, plays a short native alarm tone, then sends
 * "时间到了，..." through stock Mico ai_tts_request (root am start first, context fallback).
 */
public class ReminderReceiver extends BroadcastReceiver {
    private static final String TAG = "DaAiAI";
    private static final AtomicReference<Thread> active = new AtomicReference<>();
    private static volatile long reservedUntil;
    private static final java.util.concurrent.ScheduledExecutorService timer =
            java.util.concurrent.Executors.newSingleThreadScheduledExecutor();

    static boolean playing() {
        return active.get() != null || SystemClock.elapsedRealtime() < reservedUntil;
    }

    static void interruptPlayback() {
        Thread worker = active.get();
        if (worker != null) worker.interrupt();
    }

    @Override public void onReceive(Context context, Intent intent) {
        if (intent == null || !Reminders.ACTION_FIRE.equals(intent.getAction())) return;
        long id = intent.getLongExtra(Reminders.EXTRA_ID, -1L);
        if (id <= 0) return;
        Context app = context.getApplicationContext();
        long deadline = SystemClock.elapsedRealtime() + 8000L;
        PendingResult pending = goAsync();
        AtomicBoolean finished = new AtomicBoolean();
        Runnable finish = () -> { if (finished.compareAndSet(false, true)) pending.finish(); };
        Thread worker = new Thread(() -> {
            try { deliver(app, id, deadline); }
            finally {
                active.compareAndSet(Thread.currentThread(), null);
                finish.run();
            }
        }, "daai-reminder");
        if (!active.compareAndSet(null, worker)) {
            try { Reminders.rearm(app, id); }
            finally { finish.run(); }
            return;
        }
        java.util.concurrent.ScheduledFuture<?> watchdog = timer.schedule(() -> {
            if (active.get() == worker) worker.interrupt();
            finish.run();
        }, 8500L, java.util.concurrent.TimeUnit.MILLISECONDS);
        try { worker.start(); }
        catch (RuntimeException e) {
            watchdog.cancel(false);
            active.compareAndSet(worker, null);
            try { Reminders.rearm(app, id); } finally { finish.run(); }
        }
    }

    /** Cancellation before dispatch is retryable. Once dispatched, silence is ambiguous. */
    static final class Dispatch implements Runnable {
        private boolean sent, closed;

        @Override public synchronized void run() {
            if (closed || Thread.currentThread().isInterrupted()) throw new java.util.concurrent.CancellationException();
            sent = true;
        }

        synchronized boolean close() {
            closed = true;
            return sent;
        }
    }

    private static long remaining(long deadline, long limit) throws InterruptedException {
        long ms = deadline - SystemClock.elapsedRealtime();
        if (ms <= 0 || Thread.currentThread().isInterrupted()) throw new InterruptedException();
        return Math.min(ms, limit);
    }

    private static void deliver(Context app, long id, long deadline) {
        boolean claimed = false, accepted = false, rejected = false;
        Dispatch dispatch = new Dispatch();
        PowerManager.WakeLock wake = null;
        try {
            Reminders.Item item = Reminders.pending(app, id);
            if (item == null || !item.automatic()) return;
            // Arm before any blocking read. take() cancels this alarm on success.
            Reminders.rearm(app, id);
            if (!item.due(System.currentTimeMillis()) || SystemClock.elapsedRealtime() < reservedUntil) return;
            PowerManager pm = (PowerManager) app.getSystemService(Context.POWER_SERVICE);
            if (pm != null) {
                wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "daai:reminder");
                wake.acquire(9000L);
            }
            if (TimedWork.run(remaining(deadline, 1500), PcMic::readNow)) return;
            long wakeUntil = SystemClock.elapsedRealtime() + 1800L;
            RootBridge.execIf("input keyevent 224", 1800L,
                    () -> !PcMic.blocked() && SystemClock.elapsedRealtime() < wakeUntil
                            && Reminders.pending(app, id) != null, null);
            if (PcMic.blocked() || Reminders.pending(app, id) == null) return;
            chime(app, deadline);
            if (TimedWork.run(remaining(deadline, 1200), PcMic::readNow)) return;
            String spoken = item.message.startsWith("时间到了") ? item.message : "时间到了，" + item.message;
            remaining(deadline, 4000L);
            claimed = Reminders.claim(app, id);
            if (!claimed) return;
            XiaomiBridge.Handoff result = TimedWork.run(remaining(deadline, 4000L),
                    () -> XiaomiBridge.sendReminder(app, id, spoken, true, dispatch));
            accepted = result == XiaomiBridge.Handoff.ACCEPTED;
            rejected = result == XiaomiBridge.Handoff.REJECTED;
            if (accepted) Reminders.take(app, id);
        } catch (Exception e) {
            if (accepted) BridgeService.sLastError = "提醒已交接，移除记录失败，请核对待办提醒";
            DiagLog.w(TAG, "reminder interrupted: " + e.getClass().getSimpleName());
        } finally {
            // Clear the interrupt so that a definite rejection can be durably rescheduled.
            boolean dispatched = dispatch.close();
            Thread.interrupted();
            if (dispatched && !rejected) reservedUntil = SystemClock.elapsedRealtime() + 15000L;
            if (claimed && !accepted && !rejected && dispatched)
                BridgeService.sLastError = "提醒交接结果未知，请核对待办提醒";
            try {
                if (!accepted && (!claimed || rejected || !dispatched)) Reminders.defer(app, id, claimed, rejected && !PcMic.blocked());
            } catch (RuntimeException e) {
                BridgeService.sLastError = "提醒重排失败，请核对待办提醒";
            } finally {
                if (wake != null && wake.isHeld()) wake.release();
            }
        }
    }

    // Hardware-timed alert avoids unbounded media preparation and temporary volume boosts.
    private static void chime(Context app, long deadline) throws InterruptedException {
        SafeAudio.capStream(app, AudioManager.STREAM_ALARM);
        ToneGenerator tone = null;
        try {
            tone = new ToneGenerator(AudioManager.STREAM_ALARM, 75);
            int ms = (int) remaining(deadline, 1600);
            if (!PcMic.blocked() && tone.startTone(ToneGenerator.TONE_CDMA_ALERT_CALL_GUARD, ms))
                Thread.sleep(ms);
        } catch (RuntimeException e) {
            DiagLog.w(TAG, "alarm chime unavailable");
        } finally {
            if (tone != null) tone.release();
        }
    }
}
