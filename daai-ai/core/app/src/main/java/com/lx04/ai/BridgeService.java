package com.lx04.ai;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.media.AudioManager;
import android.os.IBinder;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import com.lx04.ai.TurnTrace.End;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Calendar;
import java.util.List;
import java.util.Locale;

/**
 * Lightweight voice router:
 *   stock MicoLauncher (lab ASR-only) --logcat--> BridgeService --own AI API--> stock Mico native UI + TTS.
 *
 * v1.6 continuous dialog:
 *   - No Vosk / custom ASR model / custom overlay capsule.
 *   - Stock Mico's own WakeupView and VPM ASR are reused for every follow-up.
 *   - We arm Mico's mReOpenMic via a native ExpectSpeech query; when the reply TTS ends, Mico
 *     re-shows WakeupView (clearing old text) and listens natively without the wake word.
 */
public class BridgeService extends Service {
    private static final String TAG = "DaAiAI";
    private static final String CHANNEL = "daai_ai";
    private static final int NOTIF_ID = 4101;

    public static final String ACTION_START = "com.lx04.ai.action.START";
    public static final String ACTION_STOP = "com.lx04.ai.action.STOP";
    public static final String ACTION_RELOAD = "com.lx04.ai.action.RELOAD";
    public static final String ACTION_SIMULATE = "com.lx04.ai.action.SIMULATE_ASR";

    // Status readable by MainActivity.
    public static volatile boolean sRunning = false;
    public static volatile boolean sRootOk = false;
    public static volatile boolean sLabOk = false;
    public static volatile String sStatus = "未启动";
    public static volatile String sMicoPid = "";
    public static volatile String sLastAsr = "";
    public static volatile String sLastReply = "";
    public static volatile String sLastError = "";
    public static volatile long sLastUpdateAt = 0L;
    public static volatile String sLastIdleClean = "";
    public static volatile long sLastIdleCleanAt = 0L;
    public static volatile String sLastScreenAction = "";
    public static volatile long sLastScreenActionAt = 0L;
    /** 当前原厂睡眠模式阶段（由原厂 mico_sleep_moded 状态同步而来）。 */
    public static volatile String sScreenPhase = "";
    public static volatile boolean sStockSleeping = false;
    public static volatile boolean sStockScheduleSynced = false;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final java.util.concurrent.ThreadPoolExecutor aiPool = new java.util.concurrent.ThreadPoolExecutor(
            2, 2, 30L, java.util.concurrent.TimeUnit.SECONDS, new java.util.concurrent.ArrayBlockingQueue<>(1), r -> {
        Thread t = new Thread(r, "daai-ai");
        t.setDaemon(true);
        return t;
    });
    private volatile java.util.concurrent.Future<?> aiFuture;
    private final Runnable aiDeadline = () -> expireModel();
    private void expireModel() {
        if (!busy || aiFuture == null) return;
        aiFuture.cancel(true);
        aiFuture = null;
        aiPool.purge();
        TURNS.model(SystemClock.elapsedRealtime(), false, 0);
        sLastError = "请求超时，未确认执行结果";
        finishReply(turnSeq, speechToken, "", sLastError, false, ChatLog.generation());
    }

    private volatile Cfg cfg;
    private volatile int configGen;
    private boolean restoring;
    private int restoreFailures;
    private int labFailures;
    private long labRetryAfter;
    private volatile boolean busy = false;
    private volatile boolean nativeSpeaking = false;
    private volatile int turnSeq = 0;
    private volatile int turnMicEpoch;
    private volatile boolean stopped;
    private int simulationGen;
    private long lastSimulationAt;
    private String lastSimulation = "";
    private volatile long lastAsrAt = 0L;
    private String lastAsrText = "";
    static final TurnTrace TURNS = new TurnTrace();
    private final TurnCommit commit = new TurnCommit();
    private volatile long lastReplyEndAt = 0L;
    private long turnStartedAt = 0L;
    private String lastReplyText = "";
    private Runnable followupTimeout;
    private final ReplyPlayback playback = new ReplyPlayback();

    private volatile LogcatWatcher logcat;
    private final AsrParser.Cursor logCursor = new AsrParser.Cursor();
    private boolean snapshotInFlight;
    private int snapshotFailures;
    private long snapshotRetryAt;
    /** Stock WakeupView native ASR listening is currently open (after a reply with mReOpenMic=true). */
    private volatile boolean followupActive = false;
    /** ExpectSpeech instruction has arrived; Mico's UiHandler.mReOpenMic is true. */
    private volatile boolean followupArmed = false;
    private long followupStartedAt = 0L;
    private volatile boolean armLoopActive = false;
    private Runnable pendingAfterArm = null;
    private Runnable pendingArmTimeout = null;

    private volatile boolean enteringLab = false;
    private boolean bridgeStarted = false;
    private static BridgeService instance;
    static volatile boolean manuallyStopped;
    private volatile boolean pendingStop, pausedForPc;
    private boolean foreground;
    private volatile long listeningUntil;
    private int speechToken = 0;
    private boolean replyTtsRequested;
    private volatile int armGen;
    private volatile long armDispatchedAt;
    private int thinkingPosts = 0;
    private int thinkingFailures = 0;
    private String lastAsrNorm = "";
    private long lastAsrNormAt = 0L;

    private final Runnable pollMic = new Runnable() {
        @Override public void run() {
            if (stopped) return;
            PcMic.refresh();
            main.postDelayed(this, PcMic.pollMs());
        }
    };

    static boolean start(Context context, Intent intent) {
        try {
            return context.startForegroundService(intent) != null;
        } catch (RuntimeException e) {
            DiagLog.w(TAG, "cannot start foreground service", e);
            return false;
        }
    }

    private boolean available() {
        return !stopped && !pendingStop && !pausedForPc && !PcMic.blocked();
    }

    static void onMicChanged(boolean held) {
        if (!held && PcMic.blocked()) return;
        BridgeService svc = instance;
        if (held) ReminderReceiver.interruptPlayback();
        if (svc != null && !svc.stopped) svc.applyMicState(held);
    }

    private void applyMicState(boolean held) {
        if (held) {
            if (!pausedForPc) {
                pausedForPc = true;
                cancelAiWork(End.MIC);
                resetIdleGuardState();
                lastAsrText = lastAsrNorm = lastReplyText = "";
            }
            setStatus(PcMic.gate.known() ? "电脑占用麦克风 · 语音暂停" : "麦克风状态未知 · 暂停并重试");
        } else if (pendingStop) {
            restoreNative();
        } else if (bridgeStarted) {
            pausedForPc = false;
            lastReplyEndAt = SystemClock.elapsedRealtime();
            setStatus("运行中 · 等待唤醒");
            main.removeCallbacks(watchdog);
            main.post(watchdog);
            requestStockScheduleSync();
        }
    }

    /** 打开爱奇艺/视频播放等需要操作前台界面的工具时，临时推迟原厂思考占位，避免盖住目标应用。 */
    private static volatile long sSuppressOverlayUntil = 0L;

    public static void suppressThinkingOverlay(long ms) {
        if (!Thread.currentThread().isInterrupted())
            sSuppressOverlayUntil = SystemClock.elapsedRealtime() + Math.max(1000L, ms);
    }

    private final Runnable watchdog = new Runnable() {
        @Override public void run() {
            if (stopped || !sRunning) return;
            if (available()) {
                if (!powerChecked && !powerInFlight && sRootOk) syncPower(true);
                expireStuckVoiceSession(SystemClock.elapsedRealtime());
                checkSnapshot(true);
            }
            main.postDelayed(this, 6000L);
        }
    };

    // 空闲守护：每 8 秒探测一次前台页面与电源空闲时间；只在服务运行且配置开启时探测。
    private volatile boolean idleProbeInFlight = false;
    private volatile boolean idleCleanInFlight = false;
    private long voicePageSince = 0L;
    private long lastVoiceRecoverAt = 0L;
    private long anrSince = 0L;
    private long lastAnrActionAt = 0L;
    private long lastIdleActionAt = 0L;
    private boolean stockScheduleInFlight;
    private boolean powerInFlight;
    private boolean powerChecked;
    private long scheduleRetryAt;
    private int scheduleFailures;

    private final Runnable idleWatchdog = new Runnable() {
        @Override public void run() {
            if (stopped || !sRunning) return;
            main.postDelayed(this, 8000L);
            if (!available()) return;
            Cfg cur = cfg;
            boolean wantSchedule = cur != null && cur.screenScheduleEnabled;
            boolean wantClean = cur != null && cur.autoCleanEnabled;
            if (Cfg.flag(BridgeService.this, "schedulePending")) requestStockScheduleSync();
            if (!wantSchedule && !wantClean) {
                resetIdleGuardState();
                return;
            }
            final long now = SystemClock.elapsedRealtime();
            if (!wantClean && isVoiceSessionActive(now)) {
                voicePageSince = 0L;
                return;
            }
            if (idleProbeInFlight) return;
            idleProbeInFlight = true;
            int gen = configGen;
            RootBridge.execIf(IdleGuard.probeCommand(), 5000L, () -> gen == configGen && available(), (ok, out) -> {
                idleProbeInFlight = false;
                if (gen != configGen || !available() || !sRunning) return;
                Cfg latest = cfg;
                if (latest == null || (!latest.autoCleanEnabled && !latest.screenScheduleEnabled)) return;
                IdleGuard.Snapshot snap = IdleGuard.parse(out, SystemClock.uptimeMillis());
                if (!ok || !snap.valid) {
                    DiagLog.w(TAG, "idle probe failed ok=" + ok + " out=" + brief(out));
                    return;
                }
                // 原厂睡眠模式调度：只校验/写入 Settings.Global.mico_sleep_moded，
                // 进入/退出屏保与睡眠模式完全由原厂 MicoLauncher SleepMode/BaseMainPage 执行。
                if (latest.screenScheduleEnabled && !stockScheduleInFlight
                        && !Cfg.flag(BridgeService.this, "schedulePending"))
                    ensureStockSchedule(snap.stockSleepJson, latest, false);
                if (latest.autoCleanEnabled) onIdleProbe(snap, latest);
            });
        }
    };

    private final Runnable speechFallback = new Runnable() {
        @Override public void run() {
            if (busy && nativeSpeaking) {
                DiagLog.w(TAG, "native TTS finish log timeout; finishing turn by timer");
                finishTurn(End.TIMER, false, SystemClock.elapsedRealtime());
            }
        }
    };

    /**
     * 模型/联网搜索超过 4.6 秒时，原厂思考页（WakeupView）会在 8 秒自动关闭，导致
     * “先退出思考，过一会才突然输出”。这里发送纯显示的「深度思考中......」占位：
     * 原厂 Mico 补丁对这段文字只显示不合成/不播报（无声），每 6.8 秒重发一次以重置
     * WakeupView 的 8 秒自动关闭计时；持续覆盖整个思考/工具链阶段（不再硬性限制 2 次），
     * 直到最终回答就绪、本轮取消或超时。回复完仍由原厂悬浮窗承载连续对话。
     */
    private final Runnable thinkingKeepAlive = new Runnable() {
        @Override public void run() {
            if (!ThinkingOverlay.shouldPost(available(), busy, nativeSpeaking,
                    replyTtsRequested, pendingAfterArm != null, thinkingPosts)) return;
            long now = SystemClock.elapsedRealtime();
            long wait = ThinkingOverlay.suppressionPollMs(now, sSuppressOverlayUntil);
            if (wait > 0L) {
                main.removeCallbacks(this);
                main.postDelayed(this, wait);
                return;
            }
            main.removeCallbacks(this);
            boolean sent = XiaomiBridge.sendAiTts(BridgeService.this, ThinkingOverlay.PLACEHOLDER, true);
            if (!sent) {
                thinkingFailures++;
                DiagLog.w(TAG, "thinking placeholder send failed attempt " + thinkingFailures);
                if (thinkingFailures < ThinkingOverlay.MAX_SEND_FAILURES
                        && ThinkingOverlay.shouldPost(available(), busy, nativeSpeaking,
                        replyTtsRequested, pendingAfterArm != null, thinkingPosts))
                    main.postDelayed(this, ThinkingOverlay.RETRY_MS);
                return;
            }
            thinkingFailures = 0;
            thinkingPosts++;
            setStatus("深度思考中…");
            DiagLog.i(TAG, "thinking placeholder #" + thinkingPosts + " (WakeupView 8s keepalive)");
            main.postDelayed(this, ThinkingOverlay.REFRESH_MS);
        }
    };

    // ------------------------------------------------------------------ lifecycle
    @Override public void onCreate() {
        super.onCreate();
        DiagLog.init(this);
        DiagLog.i(TAG, "service onCreate v" + BuildConfig.VERSION_NAME
                + " (TTS race fix + stable follow-up + local reminders)");
        instance = this;
        promote();
    }

    private void promote() {
        try {
            createChannel();
            startForeground(NOTIF_ID, buildNotification("大爱AI 正在启动…"));
            foreground = true;
        } catch (RuntimeException e) {
            DiagLog.w(TAG, "foreground notification unavailable", e);
            stopSelf();
        }
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        DiagLog.i(TAG, "onStartCommand action=" + action);
        if (stopped) {
            stopped = false;
            promote();
        }
        if (!foreground) return START_NOT_STICKY;
        Cfg previous = cfg;
        cfg = Cfg.load(this);
        if (intent != null && intent.getLongExtra("revision", cfg.revision) != cfg.revision)
            action = ACTION_RELOAD;
        if (previous != null && previous.revision != cfg.revision && !ACTION_STOP.equals(action))
            action = ACTION_RELOAD;
        Cfg.acknowledge(this, cfg.revision);
        ++configGen;
        restoring = enteringLab = false;
        powerChecked = false;
        scheduleFailures = 0;
        scheduleRetryAt = 0;
        labFailures = restoreFailures = 0;
        labRetryAfter = 0;
        main.removeCallbacks(pollMic);
        main.post(pollMic);
        boolean stop = ACTION_STOP.equals(action) || (intent == null && Cfg.flag(this, "restorePending"));
        if (stop || !cfg.enabled) {
            manuallyStopped = stop && cfg.enabled;
            pendingStop = true;
            cancelAiWork(End.PENDING_STOP);
            restoreNative();
            return pendingStop ? START_STICKY : START_NOT_STICKY;
        }
        if (!Cfg.markCurrent(this, cfg.revision, "restorePending", false)) {
            sLastError = "无法取消待恢复状态";
            shutdown();
            return START_NOT_STICKY;
        }
        pendingStop = manuallyStopped = false;
        if (!PcMic.blocked()) pausedForPc = false;
        if (ACTION_RELOAD.equals(action)) {
            cancelAiWork(End.RELOAD);
            resetIdleGuardState();
            sLastError = "";
            setStatus("运行中 · 等待唤醒");
            if (bridgeStarted) requestStockScheduleSync();
        }
        ensureBridgeStarted();
        if (PcMic.blocked()) applyMicState(true);
        if (ACTION_SIMULATE.equals(action) && intent != null && !PcMic.blocked()) {
            String text = intent.getStringExtra("text");
            if (text != null && !text.trim().isEmpty()) {
                long now = SystemClock.elapsedRealtime();
                if (text.equals(lastSimulation) && now - lastSimulationAt < 1000L) return START_STICKY;
                lastSimulation = text;
                lastSimulationAt = now;
                int gen = ++simulationGen;
                main.postDelayed(() -> {
                    if (gen == simulationGen && !stopped) handleAsrText(text, true);
                }, 250L);
            }
        }
        return START_STICKY;
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public void onDestroy() {
        DiagLog.i(TAG, "service onDestroy");
        if (instance == this) instance = null;
        stopped = true;
        sRunning = false;
        bridgeStarted = false;
        enteringLab = false;
        main.removeCallbacksAndMessages(null);
        cancelAiWork(End.DESTROY);
        if (logcat != null) { logcat.stopWatcher(); logcat = null; }
        aiPool.shutdownNow();
        super.onDestroy();
    }

    private static String switchMode(boolean enable) {
        String value = enable ? "1" : "0";
        String multi = enable ? "settings put global mico_multi_dialog 1 && "
                + "[ \"$(settings get global mico_multi_dialog)\" = 1 ] && " : "";
        return multi + "setprop persist.mi.lab.test " + value
                + " && [ \"$(getprop persist.mi.lab.test)\" = " + value + " ]"
                + " && am force-stop com.xiaomi.micolauncher && sleep 0.8"
                + " && am start -n com.xiaomi.micolauncher/.Launcher 2>&1 && sleep 1"
                + " && [ \"$(getprop persist.mi.lab.test)\" = " + value + " ]"
                + " && echo PID=$(pidof com.xiaomi.micolauncher | cut -d' ' -f1)";
    }

    private void retryRestore(int gen) {
        setStatus("原厂恢复待重试");
        main.postDelayed(() -> {
            if (gen == configGen) restoreNative();
        }, Math.min(300000L, 5000L << Math.min(6, restoreFailures++)));
    }

    private void restoreNative() {
        if (stopped || !pendingStop || restoring) return;
        final int gen = configGen;
        if (!Cfg.current(this, cfg.revision)) return;
        if (!Cfg.flag(this, "labOwned") && Cfg.flag(this, "legacyLabProbe")) {
            restoring = true;
            RootBridge.execIf("getprop persist.mi.lab.test", 10000L,
                    () -> gen == configGen && pendingStop && !stopped && Cfg.current(this, cfg.revision),
                    (ok, out) -> {
                if (gen != configGen || stopped || !pendingStop) return;
                restoring = false;
                if (!ok || !out.trim().matches("[01]?")
                        || ("1".equals(out.trim()) && !Cfg.markCurrent(this, cfg.revision, "labOwned", true))
                        || !Cfg.markCurrent(this, cfg.revision, "legacyLabProbe", false)) {
                    retryRestore(gen);
                    return;
                }
                restoreNative();
            });
            return;
        }
        if (!Cfg.flag(this, "labOwned")) {
            if (powerInFlight) return;
            if (!powerChecked && DuraSpeed.owned(this)) {
                syncPower(false);
                return;
            }
            if (Cfg.flag(this, "schedulePending")) {
                if (!PcMic.blocked()) requestStockScheduleSync();
                else setStatus("等待麦克风空闲后同步屏保");
                return;
            }
            if (Cfg.markCurrent(this, cfg.revision, "restorePending", false)) shutdown();
            else retryRestore(gen);
            return;
        }
        if (!Cfg.markCurrent(this, cfg.revision, "restorePending", true)) {
            retryRestore(gen);
            return;
        }
        if (PcMic.blocked()) {
            setStatus("等待麦克风空闲后恢复原厂");
            return;
        }
        restoring = true;
        final int epoch = PcMic.gate.epoch();
        setStatus("正在恢复原厂语音");
        RootBridge.execIf(switchMode(false), 10000L,
                () -> gen == configGen && pendingStop && !stopped && PcMic.gate.allows(epoch)
                        && Cfg.current(this, cfg.revision) && Cfg.flag(this, "restorePending"), (ok, out) -> {
            if (gen != configGen || stopped || !pendingStop) return;
            restoring = false;
            if (!RootBridge.modeStarted(ok, out) || !value(out, "PID=").matches("[1-9][0-9]*")
                    || !Cfg.restored(this, cfg.revision)) {
                retryRestore(gen);
                return;
            }
            sLabOk = false;
            restoreNative();
        });
    }

    private void shutdown() {
        pendingStop = false;
        stopped = true;
        sRunning = false;
        bridgeStarted = false;
        enteringLab = false;
        main.removeCallbacksAndMessages(null);
        cancelAiWork(End.SHUTDOWN);
        if (logcat != null) { logcat.stopWatcher(); logcat = null; }
        sStatus = cfg != null && !cfg.enabled ? "已停用（原厂小爱）" : "已停止";
        sLastUpdateAt = System.currentTimeMillis();
        foreground = false;
        stopForeground(true);
        stopSelf();
    }

    private void cancelAiWork(End reason) {
        boolean stopOutput = busy || nativeSpeaking
                || ((reason == End.MIC || reason == End.CANCEL) && SystemClock.elapsedRealtime() < listeningUntil)
                || (followupActive && reason != End.WAKE && reason != End.ASR_FINAL);
        commit.cancel();
        if (busy) recordTurn(reason, SystemClock.elapsedRealtime(), false, false);
        listeningUntil = 0;
        ++simulationGen;
        ++turnSeq;
        ++speechToken;
        cancelFollowup(reason.code);
        main.removeCallbacks(speechFallback);
        main.removeCallbacks(thinkingKeepAlive);
        busy = nativeSpeaking = replyTtsRequested = false;
        playback.reset();
        thinkingPosts = 0;
        thinkingFailures = 0;
        turnStartedAt = 0L;
        sSuppressOverlayUntil = 0L;
        main.removeCallbacks(aiDeadline);
        if (aiFuture != null) {
            aiFuture.cancel(true);
            aiPool.purge();
            aiFuture = null;
        }
        if (stopOutput) {
            XiaomiBridge.stopTts(this);
            lastReplyEndAt = SystemClock.elapsedRealtime();
        }
    }

    // ------------------------------------------------------------------ bridge setup
    private void ensureBridgeStarted() {
        if (bridgeStarted) return;
        bridgeStarted = true;
        sRunning = true;
        sLastError = "";
        setStatus("正在连接 root…");
        RootBridge.warmUp();
        main.removeCallbacks(watchdog);
        main.post(watchdog);
        main.removeCallbacks(idleWatchdog);
        main.postDelayed(idleWatchdog, 8000L);
        new Thread(() -> Reminders.rescheduleAll(getApplicationContext()), "daai-rearm").start();
        requestStockScheduleSync();
    }

    // ------------------------------------------------------------------ idle guard
    private void resetIdleGuardState() {
        voicePageSince = 0L;
        anrSince = 0L;
        lastIdleActionAt = 0L;
    }

    private void syncPower(boolean enable) {
        int gen = configGen;
        powerInFlight = true;
        DuraSpeed.sync(getApplicationContext(), enable,
                () -> !stopped && configGen == gen && Cfg.current(this, cfg.revision)
                        && (enable ? available() : pendingStop), () -> {
            powerInFlight = false;
            if (gen == configGen) powerChecked = true;
            if (!stopped && pendingStop) restoreNative();
        });
    }

    private boolean scheduleLive(Cfg expected, int gen) {
        return !stopped && gen == configGen && cfg == expected && !PcMic.blocked()
                && Cfg.current(this, expected.revision)
                && (Cfg.flag(this, "schedulePending") || (available() && expected.screenScheduleEnabled));
    }

    private void requestStockScheduleSync() {
        Cfg cur = cfg;
        int gen = configGen;
        if (cur == null || stockScheduleInFlight || SystemClock.elapsedRealtime() < scheduleRetryAt
                || !scheduleLive(cur, gen)) return;
        stockScheduleInFlight = true;
        RootBridge.execIf("settings get global " + ScreenSchedule.STOCK_SETTING_KEY, 6000L,
                () -> scheduleLive(cur, gen), (ok, out) -> {
            stockScheduleInFlight = false;
            if (!scheduleLive(cur, gen) || !ok) scheduleDone(cur, gen, false);
            else ensureStockSchedule(out.trim(), cur, true);
        });
    }

    private void scheduleDone(Cfg cur, int gen, boolean ok) {
        stockScheduleInFlight = false;
        if (stopped) return;
        if (gen != configGen || cfg != cur) {
            if (pendingStop) restoreNative();
            else requestStockScheduleSync();
            return;
        }
        if (!Cfg.current(this, cur.revision)) return;
        if (ok) {
            synchronized (Cfg.class) {
                ok = Cfg.current(this, cur.revision) && Cfg.mark(this, "schedulePending", false);
            }
        }
        sStockScheduleSynced = ok;
        if (ok) {
            scheduleRetryAt = scheduleFailures = 0;
            sLastScreenAction = cur.screenScheduleEnabled ? "已核对原厂屏保调度" : "已关闭原厂定时屏保/睡眠";
            sLastScreenActionAt = System.currentTimeMillis();
            if (pendingStop) restoreNative();
            return;
        }
        sLastError = "屏保调度尚未确认，将重试";
        long delay = Math.min(300000L, 5000L << Math.min(6, scheduleFailures++));
        scheduleRetryAt = SystemClock.elapsedRealtime() + delay;
        main.postDelayed(() -> {
            if (gen == configGen && !stopped) requestStockScheduleSync();
        }, delay);
    }

    private void ensureStockSchedule(String json, Cfg cur, boolean runtime) {
        int gen = configGen;
        if (stockScheduleInFlight || !scheduleLive(cur, gen) || SystemClock.elapsedRealtime() < scheduleRetryAt) return;
        int now = ScreenSchedule.minuteOfDay(Calendar.getInstance());
        ScreenSchedule.StockMode mode = ScreenSchedule.parseStock(json);
        sStockSleeping = mode != null && mode.enable;
        sScreenPhase = !cur.screenScheduleEnabled ? "原厂定时屏保关闭"
                : sStockSleeping ? "原厂睡眠模式" : "原厂背景屏保";
        if (!ScreenSchedule.needsStockSync(json, cur.screenScheduleEnabled, cur.screenStandbyStartMinute,
                cur.screenSleepStartMinute, now, runtime)) {
            if (runtime) scheduleDone(cur, gen, true);
            else sStockScheduleSynced = true;
            return;
        }
        stockScheduleInFlight = true;
        String desired = ScreenSchedule.buildStockJson(json, cur.screenScheduleEnabled,
                cur.screenStandbyStartMinute, cur.screenSleepStartMinute, now);
        RootBridge.execIf(ScreenSchedule.putStockCommand(desired) + " && settings get global "
                + ScreenSchedule.STOCK_SETTING_KEY, 6000L, () -> scheduleLive(cur, gen), (ok, out) ->
                scheduleDone(cur, gen, ok && scheduleLive(cur, gen) && !ScreenSchedule.needsStockSync(out,
                        cur.screenScheduleEnabled, cur.screenStandbyStartMinute, cur.screenSleepStartMinute, now, true)));
    }

    /**
     * 保险丝：AI/TTS 日志或回调异常丢失时，busy/nativeSpeaking 可能永久为 true，导致一直卡在语音页。
     * 超过 max(180 秒, AI 超时 + 120 秒) 仍处于同一轮会话时强制复位，再由语音页守护收起页面。
     */
    private void expireStuckVoiceSession(long now) {
        // Speech has its own length-based deadline, independent of the AI wait.
        if (nativeSpeaking || (!busy && !followupArmed && !armLoopActive)) {
            return;
        }
        if (turnStartedAt <= 0L) {
            turnStartedAt = now;
            return;
        }
        int timeoutSec = cfg == null ? 45 : cfg.aiTimeoutSec;
        long limitMs = Math.max(180000L, (timeoutSec + 120L) * 1000L);
        if (now - turnStartedAt <= limitMs) return;
        long stuckSec = (now - turnStartedAt) / 1000L;
        DiagLog.w(TAG, "idle: voice session stuck for " + stuckSec + "s -> force reset");
        cancelAiWork(End.STUCK);
        lastReplyEndAt = now;
        sLastError = "语音会话超时，已自动复位";
        setStatus("运行中 · 等待唤醒");
        sLastIdleClean = "已自动复位卡住的语音会话（" + stuckSec + "秒）";
        sLastIdleCleanAt = System.currentTimeMillis();
    }

    /** 语音会话/工具正在执行/刚结束后的保护时间，期间不做空闲清理。 */
    private boolean isVoiceSessionActive(long now) {
        if (now < listeningUntil || busy || nativeSpeaking || followupArmed || armLoopActive || enteringLab) return true;
        if (followupActive) return true;
        if (lastAsrAt > 0 && now - lastAsrAt < 8000L) return true;
        if (lastReplyEndAt > 0 && now - lastReplyEndAt < 8000L) return true;
        if (now < sSuppressOverlayUntil) return true;
        return false;
    }

    private boolean cleanupAllowed(Cfg expected, int gen, int epoch, long expires) {
        long now = SystemClock.elapsedRealtime();
        if (!available() || !sRunning || !PcMic.gate.allows(epoch) || gen != configGen || expected != cfg
                || !expected.autoCleanEnabled || !Cfg.current(this, expected.revision) || now >= expires
                || isVoiceSessionActive(now) || ReminderReceiver.playing()) return false;
        try {
            AudioManager audio = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
            return audio != null && !audio.isMusicActive();
        } catch (RuntimeException e) { return false; }
    }

    private void onIdleProbe(final IdleGuard.Snapshot snap, Cfg cur) {
        final long now = SystemClock.elapsedRealtime();
        int gen = configGen, epoch = PcMic.gate.epoch();
        java.util.function.BooleanSupplier fresh = () -> cleanupAllowed(cur, gen, epoch, now + 4000L);
        if (snap.isSuitePage() || !fresh.getAsBoolean()) {
            resetIdleGuardState();
            return;
        }
        // 屏幕已休眠（夜间休眠/手动熄屏）时不再清理或发送 HOME，避免夜间反复探测/清理。
        if (!snap.awake) {
            voicePageSince = 0L;
            anrSince = 0L;
            lastIdleActionAt = 0L;
            return;
        }
        // 1) 小爱语音页在会话结束后仍停留：约 12 秒后收起并回桌面。
        if (snap.isMicoVoicePage()) {
            if (voicePageSince == 0L) {
                voicePageSince = now;
                DiagLog.i(TAG, "idle: voice page lingering " + snap.describe());
            } else if (now - voicePageSince >= IdleGuard.VOICE_PAGE_GRACE_MS
                    && now - lastVoiceRecoverAt >= 20000L && !idleCleanInFlight) {
                lastVoiceRecoverAt = now;
                voicePageSince = 0L;
                idleCleanInFlight = true;
                DiagLog.w(TAG, "idle: dismiss stuck voice page " + snap.describe());
                RootBridge.execIf(IdleGuard.guarded(snap, IdleGuard.recoverVoicePageCommand()), 6000L, fresh, (ok, out) -> {
                    idleCleanInFlight = false;
                    DiagLog.i(TAG, "idle: voice page recover ok=" + ok + " " + brief(out));
                    if (available() && sRunning && ok) {
                        sLastIdleClean = "已收起卡住的小爱语音页";
                        sLastIdleCleanAt = System.currentTimeMillis();
                    }
                });
                return;
            }
        } else {
            voicePageSince = 0L;
        }
        // 2) 无响应（ANR）应用：连续 8 秒仍处于无响应状态则强制结束并回桌面。
        if (snap.anr && IdleGuard.isStoppablePkg(snap.anrPackage)) {
            if (anrSince == 0L) {
                anrSince = now;
                DiagLog.w(TAG, "idle: ANR detected " + snap.anrPackage);
            } else if (now - anrSince >= 8000L && now - lastAnrActionAt >= 20000L && !idleCleanInFlight) {
                lastAnrActionAt = now;
                anrSince = 0L;
                idleCleanInFlight = true;
                final String pkg = snap.anrPackage;
                DiagLog.w(TAG, "idle: force-stop ANR app " + pkg);
                RootBridge.execIf(IdleGuard.guarded(snap, IdleGuard.anrRecoverCommand(pkg)), 6000L, fresh, (ok, out) -> {
                    idleCleanInFlight = false;
                    DiagLog.i(TAG, "idle: ANR recover ok=" + ok + " " + brief(out));
                    if (available() && sRunning && ok && out.contains("ANR_STOPPED=" + pkg)) {
                        sLastIdleClean = "已结束无响应应用 " + pkg;
                        sLastIdleCleanAt = System.currentTimeMillis();
                    }
                });
                return;
            }
        } else {
            anrSince = 0L;
        }
        // 3) 长时间无操作：清理第三方应用；听歌/看视频/闹钟响铃时不清理。
        if (snap.isMicoAlarmLike()) {
            lastIdleActionAt = 0L;
            return;
        }
        AudioManager am = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        if (am != null && am.isMusicActive()) {
            lastIdleActionAt = 0L;
            return;
        }
        if (snap.idleMs < 0) return;
        // PowerManager uses uptime (excludes deep sleep). Compare durations, not mixed timestamps.
        long lastVoice = Math.max(lastAsrAt, lastReplyEndAt);
        long effectiveIdleMs = lastVoice > 0 ? Math.min(snap.idleMs, Math.max(0L, now - lastVoice)) : snap.idleMs;
        int idleSec = Math.max(IdleGuard.MIN_IDLE_SECONDS, Math.min(IdleGuard.MAX_IDLE_SECONDS, cur.autoCleanIdleSeconds));
        long threshold = idleSec * 1000L;
        if (effectiveIdleMs < threshold) {
            lastIdleActionAt = 0L;
            return;
        }
        if (idleCleanInFlight || now - lastIdleActionAt < 60000L) return;
        idleCleanInFlight = true;
        lastIdleActionAt = now;
        final boolean goHome = !snap.isMicoHomeOrLock();
        final List<String> targets = IdleGuard.cleanupPackages(this);
        DiagLog.i(TAG, "idle: cleanup after " + (effectiveIdleMs / 1000L) + "s (deviceIdle="
                + (snap.idleMs / 1000L) + "s, awake=" + snap.awake + " fg=" + snap.describe()
                + " goHome=" + goHome + " candidates=" + targets.size() + ")");
        RootBridge.execIf(IdleGuard.cleanupCommand(goHome, "", targets, snap), 9000L, fresh, (ok, out) -> {
            idleCleanInFlight = false;
            if (!available() || !sRunning || !ok) return;
            List<String> closed = IdleGuard.closedPackages(out);
            String msg = closed.isEmpty() ? "空闲检查完成，无运行中的第三方应用"
                    : "已自动清理：" + closed.toString();
            DiagLog.i(TAG, "idle: cleanup done ok=" + ok + " " + msg + " raw=" + brief(out));
            sLastIdleClean = msg;
            sLastIdleCleanAt = System.currentTimeMillis();
            voicePageSince = 0L;
        });
    }

    private void checkSnapshot(boolean allowEnterLab) {
        if (!available() || !sRunning || snapshotInFlight || enteringLab
                || SystemClock.elapsedRealtime() < snapshotRetryAt) return;
        snapshotInFlight = true;
        final int gen = configGen;
        final int epoch = PcMic.gate.epoch();
        final String cmd = "echo UID=$(id -u); echo LAB=$(getprop persist.mi.lab.test); "
                + "echo PID=$(pidof com.xiaomi.micolauncher | cut -d' ' -f1)";
        RootBridge.execIf(cmd, 12000L, () -> gen == configGen && available() && PcMic.gate.allows(epoch), (ok, out) -> {
            snapshotInFlight = false;
            if (stopped || !sRunning || gen != configGen) return;
            if (!available() || !PcMic.gate.allows(epoch)) return;
            String uid = value(out, "UID=");
            String lab = value(out, "LAB=");
            String pid = value(out, "PID=");
            sRootOk = ok && "0".equals(uid);
            sLabOk = sRootOk && "1".equals(lab) && pid.matches("[1-9][0-9]*") && labFailures == 0;
            sMicoPid = pid;
            sLastUpdateAt = System.currentTimeMillis();
            if (sRootOk && sLastError.startsWith("root shell 不可用")) sLastError = "";
            if (!sRootOk) {
                sLastError = "root shell 不可用: " + brief(out);
                setStatus("root 不可用，重试中…");
                snapshotRetryAt = SystemClock.elapsedRealtime() + (6000L << Math.min(4, snapshotFailures++));
                return;
            }
            snapshotRetryAt = snapshotFailures = 0;
            // Adopt an already active intercept when upgrading an enabled installation.
            if (sLabOk && !Cfg.markCurrent(this, cfg.revision, "labOwned", true)) {
                sLabOk = false;
                sLastError = "无法记录接管状态";
                return;
            }
            if (!sLabOk && allowEnterLab && !enteringLab) {
                enterLabMode();
                return;
            }
            if (!sLabOk || enteringLab) return;
            ensureLogcat();
            if (!busy && !followupActive) setStatus("运行中 · 等待唤醒");
        });
    }

    private void ensureLogcat() {
        if (logcat == null || !logcat.isAlive()) {
            if (logcat != null) logcat.stopWatcher();
            logcat = new LogcatWatcher(this);
            logcat.start();
            DiagLog.i(TAG, "logcat watcher started");
        }
    }

    /**
     * MicoLauncher must have been started while persist.mi.lab.test=1 so it uses ASR-only mode
     * (it never sends the utterance to Xiaomi NLP/TTS; our service supplies the answer).
     * mico_multi_dialog=1 keeps stock SpeechWorker in DialogSpeechMode so UiHandler handles
     * ExpectSpeech(mReOpenMic) and reopens stock WakeupView + native VPM ASR after our TTS.
     */
    private void enterLabMode() {
        if (enteringLab || !available() || labFailures >= 3 || SystemClock.elapsedRealtime() < labRetryAfter) return;
        if (!Cfg.markCurrent(this, cfg.revision, "labOwned", true)) {
            sLastError = "无法记录原厂恢复状态，未接管";
            return;
        }
        enteringLab = true;
        final int gen = configGen;
        final int epoch = PcMic.gate.epoch();
        setStatus("正在让小爱进入 Ai 接管模式…");
        RootBridge.execIf(switchMode(true), 12000L, () -> gen == configGen && available()
                && PcMic.gate.allows(epoch) && Cfg.current(this, cfg.revision) && !Cfg.flag(this, "restorePending"), (ok, out) -> {
            if (gen != configGen || stopped || !Cfg.current(this, cfg.revision)) return;
            enteringLab = false;
            if (!PcMic.gate.allows(epoch) || !available()) return;
            String pid = value(out, "PID=");
            if (!RootBridge.modeStarted(ok, out) || !pid.matches("[1-9][0-9]*")) {
                sLabOk = false;
                labRetryAfter = SystemClock.elapsedRealtime() + (15000L << labFailures++);
                sLastError = labFailures >= 3 ? "接管失败，已暂停重试，请重新加载" : "接管失败，稍后重试";
                setStatus(sLastError);
                return;
            }
            labFailures = 0;
            sMicoPid = pid;
            sLabOk = true;
            if (!available()) return;
            ensureLogcat();
            setStatus("运行中 · 等待唤醒");
        });
    }

    // ------------------------------------------------------------------ ASR / native follow-up handling
    // The ADB reader only filters and timestamps lines. All state transitions, including
    // request/start/finish, run in order on the same looper as ASR and the timers.
    private void onLogLine(LogcatWatcher source, String line, long since) {
        final int epoch = PcMic.gate.epoch();
        String pid = sMicoPid;
        if (source != logcat || !sLabOk || !PcMic.gate.allows(epoch) || !logCursor.accept(line, pid, since)) return;
        String request = AsrParser.parseTtsRequestContent(line);
        String asr = request == null ? AsrParser.parseFinal(line) : null;
        if (request == null && asr == null && !AsrParser.isExpectSpeechLine(line)
                && !isRealWakeLine(line) && !line.contains("onTtsPlayStart")
                && !line.contains("MSG_TTS_PLAY_FINISH") && !AsrParser.isFollowupDismissLine(line)) return;
        long observedAt = SystemClock.elapsedRealtime();
        final int observedArm = armGen;
        final int observedTurn = turnSeq;
        main.post(() -> {
            if (!available() || !PcMic.gate.allows(epoch) || !sRunning || source != logcat || !sLabOk || !pid.equals(sMicoPid)) return;
            if (request != null) {
                if (observedTurn == turnSeq && nativeSpeaking && replyTtsRequested) {
                    boolean playing = playback.started();
                    boolean match = playback.request(request, observedAt);
                    if (playing && !playback.started()) {
                        commit.cancel();
                        finishTurn(End.REPLACED, false, observedAt);
                        return;
                    }
                    DiagLog.i(TAG, "native TTS request matched=" + match + " seq=" + turnSeq);
                }
            } else if (asr != null) {
                handleAsrText(asr, false);
            } else if (isRealWakeLine(line)) {
                onWakeSignal();
            } else if (AsrParser.isExpectSpeechLine(line)) {
                if (observedArm == armGen && armDispatchedAt > 0 && observedAt >= armDispatchedAt) onFollowupArmed();
            } else if (line.contains("onTtsPlayStart")) {
                if (observedTurn == turnSeq && nativeSpeaking && playback.start(observedAt)) {
                    TURNS.started(observedAt);
                    DiagLog.i(TAG, "native TTS start observed seq=" + turnSeq);
                    // The pre-start fallback stays short if no speech is observed.
                    main.removeCallbacks(speechFallback);
                    main.postDelayed(speechFallback, estimateSpeechMs(lastReplyText) + 8000L);
                }
            } else if (line.contains("MSG_TTS_PLAY_FINISH")) {
                if (observedTurn == turnSeq && busy && nativeSpeaking) {
                    finishTurn(End.NATIVE_FINISH, line.contains("mReOpenMic=true"), observedAt);
                }
            } else if (AsrParser.isFollowupDismissLine(line)) {
                listeningUntil = 0;
                if (followupActive && observedAt - followupStartedAt > 1500L) {
                    onFollowupDismissed();
                } else if (AsrParser.isOverlayDismissLine(line)
                        && busy && !nativeSpeaking && !replyTtsRequested && pendingAfterArm == null
                        && SystemClock.elapsedRealtime() >= sSuppressOverlayUntil) {
                    DiagLog.w(TAG, "WakeupView dismissed while thinking -> cancel background seq=" + turnSeq);
                    cancelAiWork(End.DISMISS);
                    lastAsrText = lastAsrNorm = lastReplyText = "";
                    setStatus("运行中 · 等待唤醒");
                }
            }
        });
    }

    private static boolean isRealWakeLine(String line) {
        if (line == null) return false;
        if (line.contains("[TtsCard]: onWakeup")) {
            // Programmatic continuous follow-up logs isVoiceWakeup=false; never treat it as pre-emption.
            return line.contains("isVoiceWakeup=true");
        }
        return line.contains("onWakeupWithoutSound") || line.contains("localWakeupHandle");
    }

    /**
     * Asks stock Mico for ExpectSpeech until mReOpenMic is armed (normal ack ~0.6-1.6s).
     * generation-guarded, single chain, max 2 attempts. Only started from finishReply()
     * right before the final TTS (previously handleAsrText() and finishReply() both ran armLoop
     * in parallel, producing duplicate arm requests / acks and dialog reloads).
     */
    private void armLoop(final int seq, final int attempt, final int gen) {
        if (gen != armGen || seq != turnSeq || !available()) return;
        if (!busy || nativeSpeaking || replyTtsRequested || followupArmed || pendingAfterArm == null) {
            armLoopActive = false;
            return;
        }
        // 视频/音乐等需要操作前台应用（爱奇艺/网易云）的工具执行期间，推迟原厂悬浮窗的 ExpectSpeech 预置，
        // 否则原厂 WakeupView 会盖到目标应用上抢走 input tap；工具返回进入 finishReply 时解除抑制。
        if (SystemClock.elapsedRealtime() < sSuppressOverlayUntil) {
            armLoopActive = true;
            main.postDelayed(() -> armLoop(seq, attempt, gen), 1200L);
            return;
        }
        if (attempt >= 2) {
            DiagLog.w(TAG, "follow-up arm no ExpectSpeech ack after 2 attempts gen=" + gen);
            armLoopActive = false;
            return;
        }
        if (cfg == null || !cfg.continuous) { armLoopActive = false; return; }
        armLoopActive = true;
        DiagLog.i(TAG, "follow-up mic arm attempt " + (attempt + 1) + " gen=" + gen + " seq=" + seq);
        final long start = SystemClock.elapsedRealtime();
        XiaomiBridge.requestFollowUpMic(this,
                () -> available() && seq == turnSeq && gen == armGen && PcMic.gate.allows(turnMicEpoch),
                () -> {
                    if (seq == turnSeq && gen == armGen) armDispatchedAt = SystemClock.elapsedRealtime();
                },
                () -> main.postDelayed(() -> armLoop(seq, attempt + 1, gen),
                        Math.max(0L, start + 1400L - SystemClock.elapsedRealtime())));
    }

    private void onFollowupArmed() {
        if (followupArmed) {
            DiagLog.i(TAG, "duplicate ExpectSpeech ack ignored");
            return;
        }
        if (!busy || nativeSpeaking || replyTtsRequested || pendingAfterArm == null) {
            DiagLog.i(TAG, "stale ExpectSpeech ack ignored busy=" + busy + " speaking=" + nativeSpeaking
                    + " requested=" + replyTtsRequested + " pending=" + (pendingAfterArm != null));
            return;
        }
        followupArmed = true;
        armLoopActive = false;
        armGen++; // invalidate any remaining arm retries from this chain
        DiagLog.i(TAG, "ExpectSpeech ack -> mReOpenMic armed");
        Runnable r = pendingAfterArm;
        pendingAfterArm = null;
        if (pendingArmTimeout != null) {
            main.removeCallbacks(pendingArmTimeout);
            pendingArmTimeout = null;
        }
        if (r != null) r.run();
    }

    private void clearFollowupTimeout() {
        if (followupTimeout != null) main.removeCallbacks(followupTimeout);
        followupTimeout = null;
    }

    private void onFollowupDismissed() {
        if (!followupActive) return;
        clearFollowupTimeout();
        followupActive = false;
        followupStartedAt = 0L;
        DiagLog.i(TAG, "stock WakeupView follow-up dismissed -> idle");
        if (!busy && !nativeSpeaking) {
            setStatus("运行中 · 等待唤醒");
            closeNativeAnswerPageIfOpen(200L);
        }
    }

    private void onWakeSignal() {
        cancelAiWork(End.WAKE);
        listeningUntil = SystemClock.elapsedRealtime() + 12000L;
        lastAsrText = lastAsrNorm = "";
        lastReplyText = "";
        if (sRunning) setStatus("聆听中…");
    }

    private void clearPendingReply() {
        pendingAfterArm = null;
        if (pendingArmTimeout != null) {
            main.removeCallbacks(pendingArmTimeout);
            pendingArmTimeout = null;
        }
    }

    private void handleAsrText(String raw, boolean simulated) {
        int micEpoch = PcMic.gate.epoch();
        if (raw == null || !available()) return;
        if (stopped || !sRunning) return;
        String text = raw.trim();
        if (text.isEmpty()) return;
        if (NativeRules.isJustWakeWord(text)) return;
        if (NativeRules.stripLeadingWake(text).isEmpty()) return;
        if (cfg == null) cfg = Cfg.load(this);
        if (!cfg.enabled || !Cfg.current(this, cfg.revision)) return;
        long now = SystemClock.elapsedRealtime();
        String textNorm = AsrParser.normalizeSpeech(NativeRules.stripLeadingWake(text));
        // The real wake log may already have cancelled the old turn before this
        // final arrives. Never route a repeated "退出" to close_app(current).
        SessionCommands command = SessionCommands.match(text, followupActive, busy, nativeSpeaking);
        if (command == SessionCommands.STOP) {
            boolean endListening = followupActive && !busy;
            cancelAiWork(End.CANCEL);
            if (endListening) {
                TURNS.begin(turnSeq, now, command);
                recordTurn(End.CANCEL, SystemClock.elapsedRealtime(), false, false);
            }
            sLastAsr = text;
            sLastReply = "";
            sLastError = "";
            setStatus("运行中 · 等待唤醒");
            closeNativeAnswerPageIfOpen(200L);
            return;
        }
        if (!simulated && text.equals(lastAsrText) && now - lastAsrAt < 2200L) {
            DiagLog.i(TAG, "duplicate ASR ignored");
            return;
        }
        if (!simulated && !textNorm.isEmpty() && textNorm.equals(lastAsrNorm) && now - lastAsrNormAt < 2500L) {
            DiagLog.i(TAG, "duplicate ASR(normalized) ignored");
            return;
        }
        if (!simulated) {
            String replyRef = (nativeSpeaking || now - lastReplyEndAt < 4000L) ? lastReplyText : "";
            if (command == SessionCommands.NONE && isEcho(text, replyRef)) {
                DiagLog.i(TAG, "TTS echo ignored");
                return;
            }
        }
        lastAsrText = text;
        lastAsrAt = now;
        lastAsrNorm = textNorm;
        lastAsrNormAt = now;
        sLastAsr = text;
        sLastError = "";
        sLastUpdateAt = System.currentTimeMillis();
        cancelAiWork(End.ASR_FINAL);
        final int seq = turnSeq;
        final int mySpeech = speechToken;
        turnMicEpoch = micEpoch;
        turnStartedAt = now;
        TURNS.begin(seq, now, command);
        busy = true;
        sLastReply = "";
        if (command != SessionCommands.NONE) {
            setStatus("正在清除历史");
            ChatLog.clearAsync(getApplicationContext(), ok -> main.post(() -> {
                if (!available() || seq != turnSeq || !busy) return;
                if (!ok) {
                    TURNS.clearFailed();
                    sLastError = "历史清除未能确认，请检查存储";
                }
                finishReply(seq, mySpeech, "", ok ? command.confirmation : sLastError, ok, ChatLog.generation());
            }));
            return;
        }
        setStatus("思考中…");
        DiagLog.i(TAG, "ASR final" + (simulated ? " (simulated)" : "") + " seq=" + seq);
        // do NOT arm stock ExpectSpeech here. Arming only happens in finishReply() when the
        // final answer is ready; arming early caused placeholder TTS to consume mReOpenMic and
        // produced duplicate arm requests / text reset / dialog reload while the AI was thinking.
        // 若 4.6 秒内还没拿到最终回答，发一条原厂短 TTS 占位，避免思考页 8 秒自动退出。
        main.postDelayed(thinkingKeepAlive, ThinkingOverlay.FIRST_DELAY_MS);

        final long historyGeneration = ChatLog.generation();
        final Cfg turnConfig = cfg;
        try {
            aiPool.purge();
            aiFuture = aiPool.submit(() -> {
                List<ChatLog.Msg> history = ChatLog.historyFor(BridgeService.this, turnConfig.historyScope, text);
                AiClientLite.Result result = AiClientLite.ask(turnConfig, history, text, BridgeService.this);
                if (Thread.currentThread().isInterrupted()) return;
                long modelReturnedAt = SystemClock.elapsedRealtime();
                main.post(() -> {
                    if (!available() || !sRunning || seq != turnSeq || !busy || mySpeech != speechToken) return;
                    if (aiFuture == null) return;
                    main.removeCallbacks(aiDeadline);
                    aiFuture = null;
                    boolean ok = result.ok && result.text != null && !result.text.trim().isEmpty();
                    TURNS.model(modelReturnedAt, ok, result.executed, result.attempted, result.failed);
                    String reply = result.text != null && !result.text.trim().isEmpty() ? result.text.trim() : friendlyError(result.error);
                    if (!ok) sLastError = reply;
                    finishReply(seq, mySpeech, result.remember ? text : "", reply, ok, historyGeneration);
                });
            });
            main.postDelayed(aiDeadline, turnConfig.aiTimeoutSec * 1000L + 15000L);
        } catch (java.util.concurrent.RejectedExecutionException full) {
            sLastError = "请求繁忙，请稍后再试";
            finishReply(seq, mySpeech, "", sLastError, false, historyGeneration);
        }
    }

    /** 设置页与语音共用简短提示，避免暴露服务地址和响应正文。 */
    private static String friendlyError(String e) {
        if (e == null || e.trim().isEmpty()) return "抱歉，AI 接口暂时不可用，请稍后再试。";
        if (e.startsWith("请先在设置") || e.startsWith("语音只支持") || e.startsWith("电脑工具已关闭")
                || e.startsWith("无法获取电脑状态") || e.startsWith("连续对话开关")) return e;
        String x = e.toLowerCase(java.util.Locale.ROOT);
        if (x.contains("timeout") || x.contains("timed out") || x.contains("failed to connect")
                || x.contains("unable to resolve") || x.contains("network")) {
            return "抱歉，AI 接口连接超时了，请稍后再试。";
        }
        if (x.contains("401") || x.contains("403") || x.contains("unauthorized") || x.contains("invalid api")) {
            return "抱歉，AI 接口密钥无效，请检查设置。";
        }
        if (x.contains("429") || x.contains("rate limit") || x.contains("too many")) {
            return "抱歉，AI 接口请求太频繁，请稍后再试。";
        }
        return "抱歉，AI 接口暂时不可用，请稍后再试。";
    }

    private void finishReply(int seq, int speechId, String user, String text, boolean ok, long generation) {
        if (!available() || !sRunning || seq != turnSeq || !busy || replyTtsRequested) return;
        String reply = SpokenText.fit(text);
        sSuppressOverlayUntil = 0L; // 工具已执行完，恢复原厂悬浮窗/连续对话预置
        main.removeCallbacks(thinkingKeepAlive);
        // fastLocal 可能在本轮把「连续对话」开关写入配置，这里重新读取保证收尾判断一致。
        if (!Cfg.current(this, cfg.revision)) {
            cancelAiWork(End.RELOAD);
            return;
        }
        cfg.continuous = Cfg.continuous(this);
        sLastReply = reply;
        sLastUpdateAt = System.currentTimeMillis();
        Runnable send = () -> sendReplyTts(seq, speechId, user, reply, ok, generation);
        if (cfg.continuous && !followupArmed) {
            clearPendingReply();
            armDispatchedAt = 0L;
            final int gen = ++armGen;
            pendingAfterArm = send;
            pendingArmTimeout = () -> {
                if (pendingAfterArm != send) return;
                pendingAfterArm = null;
                pendingArmTimeout = null;
                if (seq != turnSeq || !busy || nativeSpeaking) return;
                DiagLog.w(TAG, "follow-up arm ack timeout -> send reply without reopen");
                armLoopActive = false;
                armGen++;
                send.run();
            };
            main.postDelayed(pendingArmTimeout, 3500L);
            DiagLog.i(TAG, "waiting for ExpectSpeech ack before final TTS seq=" + seq + " gen=" + gen);
            // Start a single generation-guarded arm chain now that the reply is ready.
            main.post(() -> armLoop(seq, 0, gen));
            return;
        }
        send.run();
    }

    private void sendReplyTts(int seq, int speechId, String user, String reply, boolean ok, long generation) {
        if (!available() || !sRunning || seq != turnSeq || speechId != speechToken || !PcMic.gate.allows(turnMicEpoch)
                || !busy || nativeSpeaking || replyTtsRequested) return;
        main.removeCallbacks(thinkingKeepAlive);
        clearPendingReply();
        // The follow-up flag is single-use and will be consumed by this TTS finish on Mico's side.
        followupArmed = false;
        armLoopActive = false;
        followupActive = false;
        armGen++; // invalidate any remaining arm attempts/timers
        nativeSpeaking = true;
        replyTtsRequested = true;
        lastReplyText = reply;
        setStatus(ok ? "播报中…" : "接口异常 · 播报错误提示");
        long sentAt = SystemClock.elapsedRealtime();
        boolean sent = XiaomiBridge.sendAiTts(this, reply, true);
        commit.sent(generation, user, reply, ok, sent);
        if (!sent) {
            DiagLog.w(TAG, "native UBUS send failed");
            sLastError = "无法调用小爱原生播报";
            finishTurn(End.SEND_FAILED, false, SystemClock.elapsedRealtime());
            return;
        }
        TURNS.sent(sentAt);
        playback.begin(reply, sentAt);
        long speechMs = estimateSpeechMs(reply);
        main.removeCallbacks(speechFallback);
        main.postDelayed(speechFallback, Math.min(speechMs, 45000L) + 8000L);
        DiagLog.i(TAG, "reply sent seq=" + seq + " speechId=" + speechId + " estMs=" + speechMs
                + " len=" + (reply == null ? 0 : reply.length())
                + " continuous=" + (cfg != null && cfg.continuous));
    }

    private void recordTurn(End reason, long now, boolean paired, boolean committed) {
        TurnTrace.Entry entry = TURNS.finish(reason, now, paired, committed);
        if (entry != null) DiagLog.i(TAG, entry.diagnostic());
    }

    private void finishTurn(End reason, boolean nativeReopen, long observedAt) {
        if (!busy || !nativeSpeaking) return;
        if (!available() || !sRunning || !PcMic.gate.allows(turnMicEpoch)) {
            cancelAiWork(!PcMic.gate.allows(turnMicEpoch) ? End.MIC : End.SHUTDOWN);
            return;
        }
        // finish() consumes its match. Capture start first, and leave all timers intact on a stray finish.
        boolean started = playback.started();
        if (reason == End.NATIVE_FINISH && !playback.finish(observedAt)) {
            DiagLog.i(TAG, "ignore unpaired TTS finish seq=" + turnSeq);
            return;
        }
        main.removeCallbacks(speechFallback);
        main.removeCallbacks(thinkingKeepAlive);
        clearPendingReply();
        TurnCommit.Pair pair = commit.finish(reason, started);
        TurnTrace.Entry entry = TURNS.finish(reason, observedAt, started, false);
        if (entry != null && pair != null) {
            entry.pending = true;
            ChatLog.enqueue(getApplicationContext(), cfg.historyScope, pair, saved -> {
                entry.persisted(saved);
                if (!saved && pair.generation == ChatLog.generation()) sLastError = "问答历史未保存";
                DiagLog.i(TAG, entry.diagnostic());
            });
        } else if (entry != null) DiagLog.i(TAG, entry.diagnostic());
        busy = false;
        nativeSpeaking = false;
        replyTtsRequested = false;
        playback.reset();
        thinkingPosts = 0;
        thinkingFailures = 0;
        armGen++;
        turnStartedAt = 0L;
        lastReplyEndAt = SystemClock.elapsedRealtime();
        followupArmed = false;
        armLoopActive = false;
        if (cfg != null && cfg.enabled && cfg.continuous && nativeReopen) {
            followupActive = true;
            followupStartedAt = SystemClock.elapsedRealtime();
            clearFollowupTimeout();
            int seq = turnSeq;
            followupTimeout = () -> {
                if (stopped || seq != turnSeq || busy || !followupActive) return;
                DiagLog.i(TAG, "follow-up timeout without dismiss seq=" + seq);
                onFollowupDismissed();
            };
            main.postDelayed(followupTimeout, cfg.continuousSeconds * 1000L);
            setStatus("连续聆听中…（可直接说下一句）");
            DiagLog.i(TAG, "native follow-up mic active: stock WakeupView + stock ASR");
        } else {
            followupActive = false;
            followupStartedAt = 0L;
            if (nativeReopen) XiaomiBridge.stopNativeSpeech(this);
            setStatus("运行中 · 等待唤醒");
            if (reason != End.REPLACED) closeNativeAnswerPageIfOpen(650L);
        }
    }

    /**
     * 如果前台是原厂长回答页 BaikeTextActivity，按一次返回键收起；其它应用/桌面绝不受影响。
     */
    private void closeNativeAnswerPageIfOpen(long delayMs) {
        final int seq = turnSeq;
        main.postDelayed(() -> {
            if (stopped || !sRunning || seq != turnSeq || busy || nativeSpeaking || followupActive) return;
            // Check the foreground again at dispatch, in the same shell as BACK.
            RootBridge.execIf("F=$(dumpsys window windows 2>/dev/null | grep -m1 mCurrentFocus); "
                    + "case \"$F\" in *com.xiaomi.micolauncher/*BaikeTextActivity*) input keyevent 4;; esac",
                    2500L, () -> available() && seq == turnSeq, null);
        }, Math.max(0L, delayMs));
    }

    private long estimateSpeechMs(String reply) {
        int n = reply == null ? 0 : reply.length();
        long ms = 1300L + n * 230L;
        if (ms < 1500L) ms = 1500L;
        if (ms > 480000L) ms = 480000L;
        return ms;
    }

    private static boolean isEcho(String text, String reply) {
        if (reply == null || reply.isEmpty()) return false;
        String a = normEcho(text), b = normEcho(reply);
        return (a.length() >= 2 && a.equals(b)) || (a.length() >= 5 && b.contains(a));
    }

    private static String normEcho(String s) {
        if (s == null) return "";
        return s.replaceAll("[\\s，。！？、,.!?~：:；;\"'“”‘’()（）]", "").toLowerCase(Locale.ROOT);
    }

    private void cancelFollowup(String reason) {
        clearFollowupTimeout();
        armDispatchedAt = 0L;
        if (followupActive || followupArmed) {
            DiagLog.i(TAG, "cancel native follow-up (" + reason + ") active=" + followupActive + " armed=" + followupArmed);
        }
        followupActive = false;
        followupArmed = false;
        followupStartedAt = 0L;
        armLoopActive = false;
        armGen++;
        clearPendingReply();
    }

    // ------------------------------------------------------------------ notification / status
    private void createChannel() {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        NotificationChannel ch = new NotificationChannel(CHANNEL, "大爱AI 分流服务", NotificationManager.IMPORTANCE_LOW);
        ch.setShowBadge(false);
        ch.setSound(null, null);
        nm.createNotificationChannel(ch);
    }

    private Notification buildNotification(String text) {
        Notification.Builder b = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setContentTitle("大爱AI · 小爱分流")
                .setContentText(text)
                .setOnlyAlertOnce(true).setOngoing(true);
        // Opening settings must NOT launch anything inside this package: this package must never
        // own a foreground Activity, otherwise stock Mico force-stops it on screen-off.
        try {
            Intent open = getPackageManager().getLaunchIntentForPackage("com.lx04.ai.settings");
            if (open != null) {
                open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                int flags = PendingIntent.FLAG_UPDATE_CURRENT;
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M) {
                    flags |= PendingIntent.FLAG_IMMUTABLE;
                }
                PendingIntent pi = PendingIntent.getActivity(this, 0, open, flags);
                b.setContentIntent(pi);
            }
        } catch (Throwable ignored) {}
        return b.build();
    }

    private void setStatus(String status) {
        if (!stopped && PcMic.blocked()) status = PcMic.gate.known()
                ? "电脑占用麦克风 · 语音暂停" : "麦克风状态未知 · 暂停并重试";
        sStatus = status == null ? "" : status;
        sLastUpdateAt = System.currentTimeMillis();
        if (!stopped && sRunning) {
            try {
                NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
                if (nm != null) nm.notify(NOTIF_ID, buildNotification(sStatus));
            } catch (Throwable ignored) {}
        }
    }

    // ------------------------------------------------------------------ small helpers
    private static String value(String out, String key) {
        if (out == null) return "";
        int i = out.indexOf(key);
        if (i < 0) return "";
        int start = i + key.length();
        int nl = out.indexOf('\n', start);
        String v = nl >= 0 ? out.substring(start, nl) : out.substring(start);
        return v.trim();
    }

    private static String brief(String s) {
        if (s == null) return "";
        String t = s.replace('\n', ' ').trim();
        return t.length() > 120 ? t.substring(0, 120) + "…" : t;
    }

    // ------------------------------------------------------------------ root logcat stream
    private static class LogcatWatcher extends Thread {
        private final BridgeService svc;
        private volatile boolean running = true;
        private volatile AdbClient.ShellStream stream;
        private volatile AdbClient client;

        LogcatWatcher(BridgeService svc) {
            super("daai-logcat");
            this.svc = svc;
            setDaemon(true);
        }

        void stopWatcher() {
            running = false;
            try { if (stream != null) stream.close(); } catch (Throwable ignored) {}
            try { if (client != null) client.close(); } catch (Throwable ignored) {}
            interrupt();
        }

        @Override public void run() {
            while (running) {
                AdbClient c = null;
                try {
                    c = new AdbClient("127.0.0.1", 5555);
                    client = c;
                    c.connect();
                    final long since = System.currentTimeMillis();
                    final Object bufLock = new Object();
                    final ByteArrayOutputStream pending = new ByteArrayOutputStream();
                    final AdbClient.Listener lis = new AdbClient.Listener() {
                        @Override public void onOutput(byte[] data, int len) {
                            synchronized (bufLock) {
                                for (int i = 0; i < len; i++) {
                                    byte b = data[i];
                                    if (b == '\n') {
                                        byte[] arr = pending.toByteArray();
                                        pending.reset();
                                        int n = arr.length;
                                        if (n > 0 && arr[n - 1] == '\r') n--;
                                        String line = new String(arr, 0, n, StandardCharsets.UTF_8).trim();
                                        if (!line.isEmpty()) {
                                            try { svc.onLogLine(LogcatWatcher.this, line, since); } catch (Throwable ignored) {}
                                        }
                                    } else {
                                        pending.write(b);
                                        if (pending.size() > 65536) pending.reset();
                                    }
                                }
                            }
                        }
                        @Override public void onClosed() {}
                    };
                    stream = c.openShell("logcat -v threadtime -v epoch -T 1 -s MICO.cap:V MICO.speech:D", lis, 5000L);
                    DiagLog.i(TAG, "root logcat stream opened");
                    while (running && stream != null && !stream.isClosed()) {
                        stream.awaitClosed(1000L);
                    }
                    DiagLog.w(TAG, "root logcat stream closed; reconnecting");
                } catch (Throwable t) {
                    if (running) DiagLog.w(TAG, "logcat stream error: " + t.getClass().getSimpleName());
                } finally {
                    try { if (stream != null) stream.close(); } catch (Throwable ignored) {}
                    try { if (c != null) c.close(); } catch (Throwable ignored) {}
                    stream = null;
                    client = null;
                }
                if (!running) break;
                try { Thread.sleep(1500L); } catch (InterruptedException e) { break; }
            }
        }
    }
}
