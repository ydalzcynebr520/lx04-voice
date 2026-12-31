package com.lx04.ai.settings;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

/**
 * Settings UI for the DaAi AI router. Lives in its own package (com.lx04.ai.settings) so that
 * opening this page never makes the core package (com.lx04.ai) the foreground app; stock Mico
 * only force-stops the package that was last in the foreground (this settings app), never the
 * headless core service.
 */
public class MainActivity extends Activity {
    private static final String[] PROTO_IDS = {"openai", "magpie", "anthropic", "gemini"};
    private static final String[] PROTO_LABELS = {"OpenAI", "Magpie", "Anthropic", "Gemini"};

    private final Handler main = new Handler(Looper.getMainLooper());
    // User-confirmed operations survive the page. A new page reads after earlier writes.
    private static final ExecutorService commands = Executors.newSingleThreadExecutor();
    private static final Handler completions = new Handler(Looper.getMainLooper());
    private final ExecutorService statusReads = Executors.newSingleThreadExecutor();
    private final ExecutorService pool = Executors.newFixedThreadPool(2, r -> {
        Thread t = new Thread(r, "daai-settings-ui");
        t.setDaemon(true);
        return t;
    });

    private String protocol = "openai";
    private boolean configLoaded, loading, statusInFlight;
    private long lastAutoStartAt = 0L;
    private volatile boolean resumed, disposed;
    private boolean writing, clearing, pcMicHeld;
    private final Query models = new Query(), ai = new Query(), mcp = new Query();
    private Bundle original;
    private volatile int editGeneration, statusVersion;
    private long lastWriteAt = -1000L;

    private TextView statusMain;
    private TextView statusDetail;
    private TextView lastAsrView;
    private TextView lastReplyView;
    private TextView testResult;
    private TextView loadState;
    private View form;
    private TextView[] protoButtons = new TextView[4];
    private EditText baseEdit;
    private EditText keyEdit;
    private EditText modelEdit;
    private EditText promptEdit;
    private CheckBox enabledBox;
    private CheckBox continuousBox;
    private CheckBox toolsBox;
    private CheckBox autoCleanBox;
    private EditText cleanSecondsEdit;
    private CheckBox screenScheduleBox;
    private EditText standbyStartEdit;
    private EditText sleepStartEdit;
    private CheckBox mcpEnabledBox;
    private EditText mcpUrlEdit;
    private EditText mcpTokenEdit;
    private EditText timeoutEdit;
    private EditText simEdit;

    private final Runnable refresher = new Runnable() {
        @Override public void run() {
            scheduleStatus();
            main.postDelayed(this, 1000L);
        }
    };

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN | WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        setContentView(buildUi());
        watch(this::endpointChanged, baseEdit, keyEdit, modelEdit);
        watch(this::aiChanged, promptEdit, timeoutEdit);
        watch(mcp::invalidate, mcpUrlEdit, mcpTokenEdit);
        toolsBox.setOnCheckedChangeListener((button, checked) -> aiChanged());
        mcpEnabledBox.setOnCheckedChangeListener((button, checked) -> mcp.invalidate());
        loadConfig();
    }

    private void loadConfig() {
        if (loading || configLoaded || disposed) return;
        loading = true;
        loadState.setText("正在读取设置…");
        loadState.setEnabled(false);
        enableForm(form, false);
        form.setAlpha(0.55f);
        Context app = getApplicationContext();
        commands.execute(() -> {
            if (disposed || isFinishing()) return;
            Bundle config = Remote.call(app, "getConfig", null, null);
            main.post(() -> {
                if (disposed || isFinishing()) return;
                loading = false;
                if (config.getBoolean("ok", false)) {
                    loadUi(Remote.readConfig(config));
                    original = Remote.toConfigBundle(readFields());
                    configLoaded = true;
                    editGeneration++;
                    enableForm(form, true);
                    form.setAlpha(1f);
                    loadState.setVisibility(View.GONE);
                    scheduleStatus();
                } else {
                    loadState.setText("读取设置失败，点此重试");
                    loadState.setEnabled(true);
                    Toast.makeText(this, config.getString("error", "大爱AI核心未连接"), Toast.LENGTH_LONG).show();
                }
            });
        });
    }

    private static void enableForm(View v, boolean enabled) {
        v.setEnabled(enabled);
        if (v instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) v;
            for (int i = 0; i < group.getChildCount(); i++) enableForm(group.getChildAt(i), enabled);
        }
    }

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        main.removeCallbacks(refresher);
        main.post(refresher);
    }

    @Override protected void onPause() {
        resumed = false;
        editGeneration++;
        models.invalidate();
        if (ai.pending) testResult.setVisibility(View.GONE);
        ai.invalidate();
        mcp.invalidate();
        main.removeCallbacks(refresher);
        super.onPause();
    }

    @Override protected void onDestroy() {
        disposed = true;
        main.removeCallbacksAndMessages(null);
        pool.shutdownNow();
        statusReads.shutdownNow();
        super.onDestroy();
    }

    // ------------------------------------------------------------------ UI construction
    private View buildUi() {
        ScrollView sv = new ScrollView(this);
        sv.setBackgroundColor(0xFF08080A);
        sv.setFillViewport(true);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(Ui.dp(this, 22), Ui.dp(this, 16), Ui.dp(this, 22), Ui.dp(this, 32));
        sv.addView(root, new ScrollView.LayoutParams(ScrollView.LayoutParams.MATCH_PARENT, ScrollView.LayoutParams.WRAP_CONTENT));
        root.setFocusableInTouchMode(true);
        root.setFocusable(true);
        root.requestFocus();

        // Header
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = Ui.label(this, "大爱 AI", 26, 0xFFFFFFFF);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        head.addView(title, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        TextView badge = Ui.label(this, BuildConfig.VERSION_NAME + " · 原厂小爱连续对话", 12, 0xFF3482FF);
        badge.setBackground(Ui.round(0x223482FF, 16, this));
        badge.setPadding(Ui.dp(this, 12), Ui.dp(this, 5), Ui.dp(this, 12), Ui.dp(this, 5));
        head.addView(badge);
        root.addView(head);

        TextView sub = Ui.label(this, "原厂小爱界面 · 原生 TTS · 全部请求直连自建 AI 接口", 12.5f, 0x99FFFFFF);
        root.addView(sub, Ui.lpMargin(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT, 0, Ui.dp(this, 2), 0, Ui.dp(this, 12)));

        // Status card
        LinearLayout statusCard = Ui.miCard(this);
        statusMain = Ui.label(this, "分流服务：检测中…", 16, 0xFFFFFFFF);
        statusMain.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        statusCard.addView(statusMain, Ui.lpMargin(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT, 0, Ui.dp(this, 6), 0, Ui.dp(this, 2)));
        statusDetail = Ui.label(this, "正在读取服务状态", 12, 0x99FFFFFF);
        statusCard.addView(statusDetail);
        lastAsrView = Ui.label(this, "最近语音：—", 12.5f, 0xCCFFFFFF);
        statusCard.addView(lastAsrView, Ui.lpMargin(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT, 0, Ui.dp(this, 6), 0, 0));
        lastReplyView = Ui.label(this, "最近回复：—", 12.5f, 0xCCFFFFFF);
        lastReplyView.setMaxLines(3);
        statusCard.addView(lastReplyView, Ui.lpMargin(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT, 0, Ui.dp(this, 2), 0, Ui.dp(this, 8)));
        root.addView(statusCard, Ui.lpMargin(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT, 0, 0, 0, Ui.dp(this, 12)));

        // Two-column body to fit the 800x480 landscape screen with less scrolling.
        LinearLayout columns = new LinearLayout(this);
        form = columns;
        loadState = Ui.miButton(this, "正在读取设置…", false, this::loadConfig);
        root.addView(loadState);
        columns.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout left = new LinearLayout(this);
        left.setOrientation(LinearLayout.VERTICAL);
        LinearLayout right = new LinearLayout(this);
        right.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams colLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        columns.addView(left, colLp);
        LinearLayout.LayoutParams colR = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        colR.setMargins(Ui.dp(this, 12), 0, 0, 0);
        columns.addView(right, colR);
        root.addView(columns);

        // ---------------- left: AI interface ----------------
        LinearLayout apiCard = Ui.miCard(this);
        apiCard.addView(sectionTitle("AI 接口"));
        protocol = "openai";
        LinearLayout protoRow = new LinearLayout(this);
        protoRow.setOrientation(LinearLayout.HORIZONTAL);
        for (int i = 0; i < 4; i++) {
            final int idx = i;
            TextView b = Ui.label(this, PROTO_LABELS[i], 11f, 0xFFFFFFFF);
            b.setGravity(Gravity.CENTER);
            b.setSingleLine(true);
            b.setIncludeFontPadding(false);
            b.setPadding(Ui.dp(this, 2), Ui.dp(this, 9), Ui.dp(this, 2), Ui.dp(this, 9));
            b.setOnClickListener(v -> selectProtocol(PROTO_IDS[idx]));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            if (i > 0) lp.setMargins(Ui.dp(this, 5), 0, 0, 0);
            protoRow.addView(b, lp);
            protoButtons[i] = b;
        }
        apiCard.addView(protoRow, Ui.lpMargin(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT, 0, Ui.dp(this, 3), 0, Ui.dp(this, 8)));

        apiCard.addView(fieldLabel("Base URL"));
        baseEdit = Ui.edit(this, "https://magpie.example.com/v1", "", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        apiCard.addView(baseEdit, inputLp());
        apiCard.addView(fieldLabel("API Key"));
        keyEdit = Ui.edit(this, "sk-… / xiaomilx04", "", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        apiCard.addView(keyEdit, inputLp());
        apiCard.addView(fieldLabel("模型"));
        LinearLayout modelRow = new LinearLayout(this);
        modelRow.setOrientation(LinearLayout.HORIZONTAL);
        modelEdit = Ui.edit(this, "模型 ID", "", InputType.TYPE_CLASS_TEXT);
        modelEdit.setTextSize(13f);
        modelRow.addView(modelEdit, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        TextView listBtn = Ui.miButton(this, "模型列表", false, this::fetchModels);
        LinearLayout.LayoutParams listLp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        listLp.setMargins(Ui.dp(this, 8), 0, 0, 0);
        modelRow.addView(listBtn, listLp);
        apiCard.addView(modelRow, inputLp());
        apiCard.addView(fieldLabel("系统提示词"));
        promptEdit = Ui.edit(this, "你是小爱…", "", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        promptEdit.setSingleLine(false);
        promptEdit.setMinLines(2);
        promptEdit.setMaxLines(3);
        apiCard.addView(promptEdit, inputLp());
        left.addView(apiCard, Ui.lpMargin(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT, 0, 0, 0, Ui.dp(this, 12)));

        // ---------------- left: 定时屏保与休眠 ----------------
        LinearLayout scheduleCard = Ui.miCard(this);
        scheduleCard.addView(sectionTitle("屏保与休眠"));
        screenScheduleBox = new CheckBox(this);
        screenScheduleBox.setText("启用原厂定时屏保/睡眠");
        screenScheduleBox.setTextColor(0xF2FFFFFF);
        screenScheduleBox.setTextSize(13.5f);
        screenScheduleBox.setButtonTintList(android.content.res.ColorStateList.valueOf(0xFF3482FF));
        scheduleCard.addView(screenScheduleBox, Ui.lpMargin(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT, 0, Ui.dp(this, 4), 0, Ui.dp(this, 2)));

        LinearLayout standbyRow = new LinearLayout(this);
        standbyRow.setOrientation(LinearLayout.HORIZONTAL);
        standbyRow.setGravity(Gravity.CENTER_VERTICAL);
        standbyRow.addView(Ui.label(this, "屏保开始", 13, 0xCCFFFFFF), new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        standbyStartEdit = Ui.edit(this, "07:00", "07:00", InputType.TYPE_CLASS_DATETIME | InputType.TYPE_DATETIME_VARIATION_TIME);
        standbyStartEdit.setGravity(Gravity.CENTER);
        standbyStartEdit.setTextSize(13f);
        standbyRow.addView(standbyStartEdit, Ui.lp(Ui.dp(this, 88), LinearLayout.LayoutParams.WRAP_CONTENT));
        scheduleCard.addView(standbyRow, Ui.lpMargin(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT, 0, 0, 0, Ui.dp(this, 2)));

        LinearLayout sleepRow = new LinearLayout(this);
        sleepRow.setOrientation(LinearLayout.HORIZONTAL);
        sleepRow.setGravity(Gravity.CENTER_VERTICAL);
        sleepRow.addView(Ui.label(this, "休眠开始", 13, 0xCCFFFFFF), new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        sleepStartEdit = Ui.edit(this, "23:00", "23:00", InputType.TYPE_CLASS_DATETIME | InputType.TYPE_DATETIME_VARIATION_TIME);
        sleepStartEdit.setGravity(Gravity.CENTER);
        sleepStartEdit.setTextSize(13f);
        sleepRow.addView(sleepStartEdit, Ui.lp(Ui.dp(this, 88), LinearLayout.LayoutParams.WRAP_CONTENT));
        scheduleCard.addView(sleepRow, Ui.lpMargin(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT, 0, 0, 0, Ui.dp(this, 2)));

        scheduleCard.addView(Ui.label(this, "时间格式 HH:MM。默认 07:00-23:00 由原厂自动进入背景屏保，其余时间进入原厂睡眠模式；设置会直接同步到原厂睡眠模式调度（mico_sleep_moded），由原厂自动切换，不再自行强制熄屏/亮屏。", 11.5f, 0x80FFFFFF),
                Ui.lpMargin(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT, 0, Ui.dp(this, 2), 0, Ui.dp(this, 2)));
        left.addView(scheduleCard, Ui.lpMargin(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT, 0, 0, 0, Ui.dp(this, 12)));

        // ---------------- right: behavior ----------------
        LinearLayout behaviorCard = Ui.miCard(this);
        behaviorCard.addView(sectionTitle("行为"));
        enabledBox = new CheckBox(this);
        enabledBox.setText("启用拦截（关闭=原厂）");
        enabledBox.setTextColor(0xF2FFFFFF);
        enabledBox.setTextSize(13.5f);
        enabledBox.setButtonTintList(android.content.res.ColorStateList.valueOf(0xFF3482FF));
        behaviorCard.addView(enabledBox, Ui.lpMargin(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT, 0, Ui.dp(this, 4), 0, 0));

        continuousBox = new CheckBox(this);
        continuousBox.setText("连续对话（原厂小爱悬浮窗免唤醒）");
        continuousBox.setTextColor(0xF2FFFFFF);
        continuousBox.setTextSize(13.5f);
        continuousBox.setButtonTintList(android.content.res.ColorStateList.valueOf(0xFF3482FF));
        behaviorCard.addView(continuousBox, Ui.lpMargin(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT, 0, Ui.dp(this, 2), 0, 0));

        toolsBox = new CheckBox(this);
        toolsBox.setText("允许 AI 调用设备工具与联网");
        toolsBox.setTextColor(0xF2FFFFFF);
        toolsBox.setTextSize(13.5f);
        toolsBox.setButtonTintList(android.content.res.ColorStateList.valueOf(0xFF3482FF));
        behaviorCard.addView(toolsBox, Ui.lpMargin(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT, 0, Ui.dp(this, 2), 0, 0));

        behaviorCard.addView(Ui.label(this, "原厂悬浮窗静默约 8 秒自动收起。", 11.5f, 0x99FFFFFF),
                Ui.lpMargin(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT, 0, Ui.dp(this, 2), 0, 0));
        TextView sessionHint = Ui.label(this, "追问时可直接说：换个话题、重新开始；说“退下 / 结束对话”结束连续对话。", 11.5f, 0xCCFFFFFF);
        sessionHint.setBreakStrategy(android.text.Layout.BREAK_STRATEGY_BALANCED);
        behaviorCard.addView(sessionHint, Ui.lpMargin(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT, 0, Ui.dp(this, 2), 0, Ui.dp(this, 4)));

        LinearLayout toRow = new LinearLayout(this);
        toRow.setOrientation(LinearLayout.HORIZONTAL);
        toRow.setGravity(Gravity.CENTER_VERTICAL);
        toRow.addView(Ui.label(this, "AI 接口超时（秒，5-180）", 13, 0xCCFFFFFF), new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        timeoutEdit = Ui.edit(this, "45", "45", InputType.TYPE_CLASS_NUMBER);
        timeoutEdit.setGravity(Gravity.CENTER);
        toRow.addView(timeoutEdit, Ui.lp(Ui.dp(this, 76), LinearLayout.LayoutParams.WRAP_CONTENT));
        behaviorCard.addView(toRow, Ui.lpMargin(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT, 0, 0, 0, Ui.dp(this, 2)));

        autoCleanBox = new CheckBox(this);
        autoCleanBox.setText("空闲自动清理");
        autoCleanBox.setTextColor(0xF2FFFFFF);
        autoCleanBox.setTextSize(13.5f);
        autoCleanBox.setButtonTintList(android.content.res.ColorStateList.valueOf(0xFF3482FF));
        behaviorCard.addView(autoCleanBox, Ui.lpMargin(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT, 0, Ui.dp(this, 2), 0, 0));

        LinearLayout cleanRow = new LinearLayout(this);
        cleanRow.setOrientation(LinearLayout.HORIZONTAL);
        cleanRow.setGravity(Gravity.CENTER_VERTICAL);
        cleanRow.addView(Ui.label(this, "空闲超时（秒）", 13, 0xCCFFFFFF), new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        cleanSecondsEdit = Ui.edit(this, "180", "180", InputType.TYPE_CLASS_NUMBER);
        cleanSecondsEdit.setGravity(Gravity.CENTER);
        cleanRow.addView(cleanSecondsEdit, Ui.lp(Ui.dp(this, 76), LinearLayout.LayoutParams.WRAP_CONTENT));
        behaviorCard.addView(cleanRow, Ui.lpMargin(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT, 0, 0, 0, Ui.dp(this, 2)));
        behaviorCard.addView(Ui.label(this, "无操作且未听歌/看视频/语音会话时，超时自动清理并回桌面（30-1800 秒）；卡住的小爱语音页约 12 秒收起。", 11.5f, 0x80FFFFFF),
                Ui.lpMargin(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT, 0, 0, 0, Ui.dp(this, 2)));

        behaviorCard.addView(divider());
        behaviorCard.addView(sectionTitle("模拟一句语音提问"));
        simEdit = Ui.edit(this, "例如：用一句话介绍你自己", "", InputType.TYPE_CLASS_TEXT);
        behaviorCard.addView(simEdit, inputLp());
        LinearLayout simRow = new LinearLayout(this);
        simRow.setOrientation(LinearLayout.HORIZONTAL);
        TextView simBtn = Ui.miButton(this, "保存更改并发送", true, this::simulateAsk);
        simBtn.setTextSize(13f);
        simBtn.setPadding(Ui.dp(this, 6), Ui.dp(this, 10), Ui.dp(this, 6), Ui.dp(this, 10));
        simRow.addView(simBtn, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        TextView clearBtn = Ui.miButton(this, "清空记忆", false, this::clearHistory);
        LinearLayout.LayoutParams clearLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        clearLp.setMargins(Ui.dp(this, 8), 0, 0, 0);
        simRow.addView(clearBtn, clearLp);
        behaviorCard.addView(simRow, Ui.lpMargin(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT, 0, Ui.dp(this, 8), 0, Ui.dp(this, 4)));
        right.addView(behaviorCard, Ui.lpMargin(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT, 0, 0, 0, Ui.dp(this, 12)));

        // ---------------- Windows 电脑 MCP（codex-mcp-http-plugin） ----------------
        LinearLayout mcpCard = Ui.miCard(this);
        mcpCard.addView(sectionTitle("电脑 MCP（Codex 插件）"));
        mcpEnabledBox = new CheckBox(this);
        mcpEnabledBox.setText("启用电脑 MCP（pc_ 工具）");
        mcpEnabledBox.setTextColor(0xF2FFFFFF);
        mcpEnabledBox.setTextSize(13.5f);
        mcpEnabledBox.setButtonTintList(android.content.res.ColorStateList.valueOf(0xFF3482FF));
        mcpCard.addView(mcpEnabledBox, Ui.lpMargin(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT, 0, Ui.dp(this, 4), 0, 0));
        mcpCard.addView(fieldLabel("MCP 地址（Streamable HTTP）"));
        mcpUrlEdit = Ui.edit(this, "http://192.0.2.20:8765/mcp", "", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        mcpUrlEdit.setTextSize(13f);
        mcpCard.addView(mcpUrlEdit, inputLp());
        mcpCard.addView(fieldLabel("Bearer Token"));
        mcpTokenEdit = Ui.edit(this, "电脑端 config.json 中的 token", "", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        mcpTokenEdit.setTransformationMethod(android.text.method.PasswordTransformationMethod.getInstance());
        mcpTokenEdit.setTextSize(13f);
        mcpCard.addView(mcpTokenEdit, inputLp());
        LinearLayout mcpRow = new LinearLayout(this);
        mcpRow.setOrientation(LinearLayout.HORIZONTAL);
        TextView mcpTestBtn = Ui.miButton(this, "测试电脑 MCP", false, this::testMcp);
        mcpTestBtn.setTextSize(13f);
        mcpRow.addView(mcpTestBtn, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        TextView mcpHint = Ui.label(this, "Codex 同款电脑工具", 11.5f, 0x80FFFFFF);
        mcpHint.setSingleLine(true);
        mcpHint.setPadding(Ui.dp(this, 8), 0, 0, 0);
        mcpRow.addView(mcpHint, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        mcpCard.addView(mcpRow, Ui.lpMargin(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT, 0, 0, 0, Ui.dp(this, 2)));
        right.addView(mcpCard, Ui.lpMargin(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT, 0, 0, 0, Ui.dp(this, 12)));

        LinearLayout actionCard = Ui.miCard(this);
        TextView testBtn = Ui.miButton(this, "测试 AI 连接", false, this::testConnection);
        actionCard.addView(testBtn, Ui.lpMargin(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT, 0, Ui.dp(this, 4), 0, Ui.dp(this, 8)));
        TextView saveBtn = Ui.miButton(this, "保存设置", true, this::saveAndReload);
        actionCard.addView(saveBtn, Ui.lpMargin(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT, 0, 0, 0, Ui.dp(this, 4)));
        testResult = Ui.label(this, "", 12.5f, 0xCCFFFFFF);
        testResult.setVisibility(View.GONE);
        actionCard.addView(testResult, Ui.lpMargin(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT, 0, Ui.dp(this, 8), 0, Ui.dp(this, 6)));
        right.addView(actionCard);

        TextView note = Ui.label(this, "设置页是独立小包；核心 com.lx04.ai 不含任何界面，只运行后台分流服务。\n小爱只保留唤醒与语音识别，所有请求直连自建 AI 接口（可调用设备工具、联网搜索、网易云音乐），再由小爱原生页面与 TTS 回复。", 12, 0x80FFFFFF);
        note.setLineSpacing(Ui.dp(this, 2), 1f);
        root.addView(note, Ui.lpMargin(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT, Ui.dp(this, 4), Ui.dp(this, 16), Ui.dp(this, 4), 0));

        return sv;
    }

    private TextView sectionTitle(String s) {
        TextView t = Ui.label(this, s, 14, 0xFFFFFFFF);
        t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        t.setPadding(0, Ui.dp(this, 6), 0, Ui.dp(this, 2));
        return t;
    }

    private TextView fieldLabel(String s) {
        TextView t = Ui.label(this, s, 12, 0x99FFFFFF);
        t.setPadding(Ui.dp(this, 2), Ui.dp(this, 2), 0, Ui.dp(this, 2));
        return t;
    }

    private LinearLayout.LayoutParams inputLp() {
        return Ui.lpMargin(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT, 0, 0, 0, Ui.dp(this, 6));
    }

    private View divider() {
        View v = new View(this);
        v.setBackgroundColor(0x22FFFFFF);
        v.setLayoutParams(Ui.lpMargin(LinearLayout.LayoutParams.MATCH_PARENT, Math.max(1, Ui.dp(this, 0.5f)), 0, Ui.dp(this, 8), 0, Ui.dp(this, 4)));
        return v;
    }

    // ------------------------------------------------------------------ load/save
    private void loadUi(Remote.Config c) {
        protocol = c.protocol == null ? "openai" : c.protocol;
        selectProtocol(protocol, false);
        baseEdit.setText(c.baseUrl);
        keyEdit.setText(c.apiKey);
        modelEdit.setText(c.model);
        promptEdit.setText(c.systemPrompt);
        enabledBox.setChecked(c.enabled);
        continuousBox.setChecked(c.continuous);
        toolsBox.setChecked(c.tools);
        autoCleanBox.setChecked(c.autoCleanEnabled);
        cleanSecondsEdit.setText(String.valueOf(c.autoCleanIdleSeconds));
        screenScheduleBox.setChecked(c.screenScheduleEnabled);
        standbyStartEdit.setText(fmtHm(c.screenStandbyStartMinute));
        sleepStartEdit.setText(fmtHm(c.screenSleepStartMinute));
        mcpEnabledBox.setChecked(c.mcpEnabled);
        mcpUrlEdit.setText(c.mcpUrl);
        mcpTokenEdit.setText(c.mcpToken);
        timeoutEdit.setText(String.valueOf(c.aiTimeoutSec));
    }

    private void selectProtocol(String id) {
        selectProtocol(id, true);
    }

    private void selectProtocol(String id, boolean switchDefaultUrl) {
        String oldDefault = defaultBase(protocol);
        String old = protocol;
        protocol = id;
        int selected = 0;
        for (int i = 0; i < PROTO_IDS.length; i++) {
            if (PROTO_IDS[i].equals(protocol)) selected = i;
        }
        for (int i = 0; i < protoButtons.length; i++) {
            TextView b = protoButtons[i];
            if (b == null) continue;
            boolean sel = i == selected;
            b.setTextColor(sel ? 0xFFFFFFFF : 0x99FFFFFF);
            b.setBackground(Ui.round(sel ? 0xFF3482FF : 0xFF2C2C2E, 14, this));
        }
        if (switchDefaultUrl && baseEdit != null && old != null && !old.equals(id)) {
            endpointChanged();
            String cur = baseEdit.getText().toString().trim();
            if (cur.isEmpty() || cur.equals(oldDefault)) baseEdit.setText(defaultBase(id));
        }
    }

    private static String defaultBase(String proto) {
        if ("anthropic".equals(proto)) return "https://api.anthropic.com/v1";
        if ("gemini".equals(proto)) return "https://generativelanguage.googleapis.com/v1beta";
        if ("magpie".equals(proto)) return "https://magpie.example.com/v1";
        return "https://api.openai.com/v1";
    }

    private Remote.Config readFields() {
        Remote.Config c = new Remote.Config();
        c.protocol = protocol;
        c.baseUrl = baseEdit.getText().toString().trim();
        c.apiKey = keyEdit.getText().toString().trim();
        c.model = modelEdit.getText().toString().trim();
        c.systemPrompt = promptEdit.getText().toString().trim();
        c.enabled = enabledBox.isChecked();
        c.continuous = continuousBox.isChecked();
        c.tools = toolsBox.isChecked();
        c.autoCleanEnabled = autoCleanBox.isChecked();
        int cleanSec = 180;
        try { cleanSec = Integer.parseInt(cleanSecondsEdit.getText().toString().trim()); } catch (Throwable ignored) {}
        if (cleanSec < 30) cleanSec = 30;
        if (cleanSec > 1800) cleanSec = 1800;
        c.autoCleanIdleSeconds = cleanSec;
        c.screenScheduleEnabled = screenScheduleBox.isChecked();
        int standbyStart = parseHm(standbyStartEdit.getText().toString());
        int sleepStart = parseHm(sleepStartEdit.getText().toString());
        if (standbyStart < 0 || sleepStart < 0 || standbyStart == sleepStart) {
            // Keep the last confirmed pair out of the delta when the disabled schedule is incomplete.
            standbyStart = original == null ? c.screenStandbyStartMinute : original.getInt("screenStandbyStartMinute");
            sleepStart = original == null ? c.screenSleepStartMinute : original.getInt("screenSleepStartMinute");
        }
        c.screenStandbyStartMinute = standbyStart;
        c.screenSleepStartMinute = sleepStart;
        c.mcpEnabled = mcpEnabledBox.isChecked();
        c.mcpUrl = mcpUrlEdit.getText().toString().trim();
        c.mcpToken = mcpTokenEdit.getText().toString().trim();
        int timeout = 45;
        try { timeout = Integer.parseInt(timeoutEdit.getText().toString().trim()); } catch (Throwable ignored) {}
        if (timeout < 5) timeout = 5;
        if (timeout > 180) timeout = 180;
        c.aiTimeoutSec = timeout;
        return c;
    }

    // ------------------------------------------------------------------ actions
    private boolean validateSchedule() {
        if (!configLoaded) {
            Toast.makeText(this, "请先读取设置，失败后可在本页重试", Toast.LENGTH_LONG).show();
            return false;
        }
        if (screenScheduleBox == null || !screenScheduleBox.isChecked()) return true;
        int start = parseHm(standbyStartEdit.getText().toString());
        int end = parseHm(sleepStartEdit.getText().toString());
        if (start < 0 || end < 0) {
            Toast.makeText(this, "时间格式应为 HH:MM，例如 07:00、23:00", Toast.LENGTH_LONG).show();
            return false;
        }
        if (start == end) {
            Toast.makeText(this, "屏保开始时间与休眠开始时间不能相同", Toast.LENGTH_LONG).show();
            return false;
        }
        return true;
    }

    private static String fmtHm(int minuteOfDay) {
        int m = minuteOfDay % 1440;
        if (m < 0) m += 1440;
        return String.format(Locale.ROOT, "%02d:%02d", m / 60, m % 60);
    }

    private static int parseHm(String raw) {
        if (raw == null) return -1;
        String s = raw.trim().replace('：', ':').replace('。', '.').replace('.', ':');
        if (s.isEmpty()) return -1;
        try {
            int h;
            int m;
            if (s.contains(":")) {
                String[] p = s.split(":");
                if (p.length != 2) return -1;
                String hs = p[0].trim();
                String ms = p[1].trim();
                if (hs.isEmpty() || ms.isEmpty() || hs.length() > 2 || ms.length() > 2) return -1;
                h = Integer.parseInt(hs);
                m = Integer.parseInt(ms);
            } else if (s.matches("\\d{3,4}")) {
                h = Integer.parseInt(s.substring(0, s.length() - 2));
                m = Integer.parseInt(s.substring(s.length() - 2));
            } else if (s.matches("\\d{1,2}")) {
                h = Integer.parseInt(s);
                m = 0;
            } else {
                return -1;
            }
            if (h < 0 || h > 23 || m < 0 || m > 59) return -1;
            return h * 60 + m;
        } catch (Throwable ignored) {
            return -1;
        }
    }

    // Only send fields edited on this page. Keep concurrent voice/ADB edits to other fields.
    private Bundle edits(Bundle next) {
        Bundle changes = new Bundle(next);
        for (String key : next.keySet()) {
            if (java.util.Objects.equals(next.get(key), original.get(key))) changes.remove(key);
        }
        return changes;
    }

    private void watch(Runnable changed, EditText... inputs) {
        TextWatcher watcher = new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) { }
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) { }
            @Override public void afterTextChanged(Editable s) { if (configLoaded) changed.run(); }
        };
        for (EditText input : inputs) input.addTextChangedListener(watcher);
    }

    private void endpointChanged() {
        models.invalidate();
        aiChanged();
    }

    private void aiChanged() {
        ai.invalidate();
        testResult.setVisibility(View.GONE);
    }

    // Each query owns its revision, pending flag and dialog. A stale reply cannot clear a newer request.
    private final class Query {
        private volatile int version;
        private boolean pending;
        private AlertDialog dialog;

        void invalidate() {
            version++;
            pending = false;
            if (dialog != null) dialog.dismiss();
            dialog = null;
        }

        boolean available() { return configLoaded && resumed && !disposed && !pending; }

        void run(String method, Bundle args, Consumer<Bundle> result) {
            int id = version;
            pending = true;
            Context app = getApplicationContext();
            pool.execute(() -> {
                if (id != version || !resumed || disposed || isFinishing()) return;
                Bundle response = Remote.call(app, method, null, args);
                main.post(() -> {
                    if (id != version || !resumed || disposed || isFinishing()) return;
                    pending = false;
                    result.accept(response);
                });
            });
        }

        void show(String title, String message) {
            dialog = new AlertDialog.Builder(MainActivity.this).setTitle(title).setMessage(message)
                    .setPositiveButton("好", null).show();
        }
    }

    private void fetchModels() {
        if (!models.available()) return;
        int version = models.version;
        Bundle arg = new Bundle();
        arg.putString("protocol", protocol);
        arg.putString("baseUrl", baseEdit.getText().toString().trim());
        arg.putString("apiKey", keyEdit.getText().toString().trim());
        Toast.makeText(this, "正在获取模型列表…", Toast.LENGTH_SHORT).show();
        models.run("listModels", arg, r -> {
            if (!r.getBoolean("ok", false)) {
                models.show("获取模型列表失败", r.getString("error", "未知错误"));
                return;
            }
            ArrayList<String> list = r.getStringArrayList("models");
            if (list == null || list.isEmpty()) {
                models.show("获取模型列表失败", "接口返回了空模型列表");
                return;
            }
            final String[] items = list.toArray(new String[0]);
            models.dialog = new AlertDialog.Builder(this)
                    .setTitle("选择模型（" + items.length + "）")
                    .setItems(items, (d, which) -> {
                        if (version == models.version && resumed && !disposed && !isFinishing())
                            modelEdit.setText(items[which]);
                    })
                    .setNegativeButton("取消", null)
                    .show();
        });
    }

    private void testConnection() {
        if (!ai.available()) return;
        Remote.Config c = readFields();
        testResult.setVisibility(View.VISIBLE);
        testResult.setText("正在测试 " + c.model + " …");
        testResult.setTextColor(0xCCFFFFFF);
        ai.run("testAi", Remote.toConfigBundle(c), r -> {
            if (r.getBoolean("ok", false)) {
                String text = r.getString("text", "");
                testResult.setText("✓ 连接成功：" + text);
                testResult.setTextColor(0xFF6EDB8F);
                ai.show("测试成功", text);
            } else {
                String err = r.getString("error", "未知错误");
                testResult.setText("✗ 测试失败：" + err);
                testResult.setTextColor(0xFFFF6B6B);
                ai.show("测试失败", err);
            }
        });
    }

    private void testMcp() {
        if (!mcp.available()) return;
        Toast.makeText(this, "正在测试电脑 MCP…", Toast.LENGTH_SHORT).show();
        mcp.run("testMcp", Remote.toConfigBundle(readFields()), r -> {
            if (r.getBoolean("ok", false)) {
                mcp.show("电脑 MCP 连接成功", r.getString("message", "已连接"));
            } else {
                mcp.show("电脑 MCP 连接失败", r.getString("error", r.getString("message", "未知错误")));
            }
        });
    }

    private boolean canWrite() {
        return configLoaded && !writing && android.os.SystemClock.elapsedRealtime() - lastWriteAt >= 700L;
    }

    private void beginWrite() {
        editGeneration++;
        lastWriteAt = android.os.SystemClock.elapsedRealtime();
        writing = true;
    }

    private void finishWrite(Bundle result, Bundle next) {
        writing = false;
        if (result != null && result.getBoolean("ok", false)) original = next;
        if (!disposed && !isFinishing()) scheduleStatus();
    }

    private void simulateAsk() {
        if (!canWrite()) return;
        if (pcMicHeld) {
            Toast.makeText(this, "电脑使用麦克风期间暂停语音", Toast.LENGTH_SHORT).show();
            return;
        }
        String q = simEdit.getText().toString().trim();
        if (q.isEmpty()) {
            Toast.makeText(this, "先输入一句模拟语音", Toast.LENGTH_SHORT).show();
            return;
        }
        if (!validateSchedule()) return;
        final Remote.Config c = readFields();
        if (!c.enabled) {
            Toast.makeText(this, "请先勾选“启用拦截”", Toast.LENGTH_SHORT).show();
            return;
        }
        Context app = getApplicationContext();
        beginWrite();
        Bundle next = Remote.toConfigBundle(c);
        Bundle changes = edits(next);
        Toast.makeText(this, changes.isEmpty() ? "正在发送…" : "正在保存更改并发送…", Toast.LENGTH_SHORT).show();
        commands.execute(() -> {
            Bundle saved = changes.isEmpty() ? null : Remote.call(app, "setConfig", null, changes);
            boolean canSend = saved == null || saved.getBoolean("ok", false);
            Bundle sent = canSend ? Remote.call(app, "simulateAsr", q, null) : null;
            completions.post(() -> {
                finishWrite(saved, next);
                String message;
                if (!canSend) {
                    message = "保存失败，未发送：" + saved.getString("error", "未知错误");
                } else {
                    String prefix = saved == null ? "" : "设置已保存，";
                    message = prefix + (sent.getBoolean("ok", false) ? "已发送，回复将出现在小爱原生界面"
                            : "发送失败：" + sent.getString("error", "未知错误"));
                }
                Toast.makeText(app, message, Toast.LENGTH_LONG).show();
            });
        });
    }

    private void clearHistory() {
        if (!configLoaded || clearing) return;
        clearing = true;
        Context app = getApplicationContext();
        commands.execute(() -> {
            Bundle r = Remote.call(app, "clearHistory", null, null);
            completions.post(() -> {
                clearing = false;
                Toast.makeText(app, r.getBoolean("ok", false) ? "已清空对话记忆" : "清空失败：" + r.getString("error", "未知错误"), Toast.LENGTH_SHORT).show();
            });
        });
    }

    private void saveAndReload() {
        if (!canWrite() || !validateSchedule()) return;
        beginWrite();
        Context app = getApplicationContext();
        Toast.makeText(this, "正在保存设置…", Toast.LENGTH_SHORT).show();
        Bundle next = Remote.toConfigBundle(readFields());
        Bundle changes = edits(next);
        commands.execute(() -> {
            Bundle r = Remote.call(app, "setConfig", null, changes);
            completions.post(() -> {
                finishWrite(r, next);
                Toast.makeText(app, r.getBoolean("ok", false) ? "设置已保存" : "保存失败：" + r.getString("error", "未知错误"), Toast.LENGTH_LONG).show();
            });
        });
    }

    // ------------------------------------------------------------------ live status
    private boolean current(int generation) {
        return resumed && !disposed && !isFinishing() && generation == editGeneration;
    }

    private void scheduleStatus() {
        if (!resumed || disposed || statusInFlight || writing) return;
        int generation = editGeneration;
        statusInFlight = true;
        Context app = getApplicationContext();
        statusReads.execute(() -> {
            Bundle st = current(generation) ? Remote.call(app, "getStatus", null, null) : null;
            main.post(() -> {
                statusInFlight = false;
                if (st == null || !current(generation)) return;
                int version = ++statusVersion;
                applyStatus(st);
                long now = android.os.SystemClock.elapsedRealtime();
                if (st.getBoolean("ok", false) && configLoaded && st.getBoolean("enabled", false)
                        && !st.getBoolean("running", true) && !st.getBoolean("pcMicHeld", true)
                        && !st.getBoolean("manuallyStopped", true)
                        && (lastAutoStartAt == 0 || now - lastAutoStartAt > 8000L)) {
                    lastAutoStartAt = now;
                    commands.execute(() -> {
                        if (current(generation) && version == statusVersion)
                            Remote.call(app, "start", null, null);
                    });
                }
            });
        });
    }

    private void syncSwitch(Bundle status, String key, CheckBox box) {
        if (!status.containsKey(key)) return;
        boolean saved = status.getBoolean(key);
        if (box.isChecked() == original.getBoolean(key)) box.setChecked(saved);
        original.putBoolean(key, saved);
    }

    private void applyStatus(Bundle st) {
        if (statusMain == null) return;
        if (st == null) st = new Bundle();
        if (!st.getBoolean("ok", true)) {
            statusMain.setText("分流服务：核心未连接");
            statusDetail.setText(st.getString("error", "请确认已安装大爱AI核心服务"));
            lastAsrView.setText("最近语音：—");
            lastReplyView.setText("最近回复：—");
            return;
        }
        boolean running = st.getBoolean("running", false);
        boolean enabled = st.getBoolean("enabled", enabledBox != null && enabledBox.isChecked());
        pcMicHeld = st.getBoolean("pcMicHeld", false);
        if (configLoaded && !writing) {
            syncSwitch(st, "enabled", enabledBox);
            syncSwitch(st, "continuous", continuousBox);
        }
        String status = st.getString("status", "");
        if (pcMicHeld) {
            statusMain.setText("电脑正在使用麦克风 · 小爱语音暂停");
        } else if (running) {
            statusMain.setText("分流服务：" + (status == null || status.isEmpty() ? "运行中" : status));
        } else if (configLoaded && !enabled) {
            statusMain.setText("分流服务：已停用（原厂小爱）");
        } else {
            statusMain.setText("分流服务：未运行");
        }
        String detail = "root " + (st.getBoolean("rootOk", false) ? "✓" : "—")
                + " · ASR-only " + (st.getBoolean("labOk", false) ? "✓" : "—");
        String pid = st.getString("micoPid", "");
        if (pid != null && !pid.isEmpty()) detail += " · 小爱 PID " + pid;
        String screenPhase = st.getString("screenPhase", "");
        if (screenPhase != null && !screenPhase.isEmpty()) detail += " · " + screenPhase;
        if (st.containsKey("reminderCount")) detail += " · 待提醒 " + st.getInt("reminderCount");
        String err = st.getString("lastError", "");
        if (err != null && !err.isEmpty()) detail += " · " + err;
        statusDetail.setText(detail);
        String a = st.getString("lastAsr", "");
        lastAsrView.setText("最近语音：" + (a == null || a.isEmpty() ? "—" : a));
        String rep = st.getString("lastReply", "");
        lastReplyView.setText("最近回复：" + (rep == null || rep.isEmpty() ? "—" : rep));
    }
}
