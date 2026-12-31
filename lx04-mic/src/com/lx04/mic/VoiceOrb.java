package com.lx04.mic;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.view.View;

/** A large, soft glass capsule with a cached fluid orb and a live microphone waveform. */
final class VoiceOrb extends View {
    private static final float DESIGN_W = 420f, DESIGN_H = 112f;
    private final Paint glass = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint outline = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint orb = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint subtext = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint wave = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path clip = new Path();
    private final Path wavePath = new Path();
    private final Shader glassShader = new LinearGradient(0, 0, 0, DESIGN_H,
            new int[]{0xEE14243B, 0xE80C1528, 0xEE111A31}, null, Shader.TileMode.CLAMP);
    private final Shader[] blobs = {
            light(0xFF71FFE4, 0xFF087BFF),
            light(0xFFFFA9EE, 0xFF723DFF),
            light(0xFFFFFFFF, 0xFF16C8FF),
            light(0xFFFF8CD7, 0xFF2F56FF)
    };
    private final Shader halo = new RadialGradient(0, 0, 48,
            new int[]{0xC84BFFFF, 0x754B96FF, 0x004B96FF},
            new float[]{0f, .48f, 1f}, Shader.TileMode.CLAMP);
    private final Shader highlight = new RadialGradient(-8, -10, 25,
            new int[]{0xDFFFFFFF, 0x44BFFFFF, 0x00FFFFFF}, null, Shader.TileMode.CLAMP);
    private long lastFrame;
    private float level, seconds;
    private MicState.Phase previous;

    VoiceOrb(Context context) {
        super(context);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_YES);
        glass.setShader(glassShader);
        outline.setStyle(Paint.Style.STROKE);
        outline.setStrokeWidth(1.5f);
        orb.setStyle(Paint.Style.FILL);
        text.setTypeface(Typeface.DEFAULT_BOLD);
        subtext.setTypeface(Typeface.DEFAULT);
        wave.setStyle(Paint.Style.STROKE);
        wave.setStrokeCap(Paint.Cap.ROUND);
        clip.addCircle(0, 0, 31, Path.Direction.CW);
    }

    private static Shader light(int center, int edge) {
        return new RadialGradient(0, 0, 34,
                new int[]{center, edge, edge & 0xFFFFFF}, new float[]{0f, .5f, 1f}, Shader.TileMode.CLAMP);
    }

    static String label(MicState.Phase phase) {
        switch (phase) {
            case PREPARING: return "准备麦克风";
            case WAITING: return "等待蓝牙连接";
            case CONNECTING: return "正在连接";
            case STREAMING: return "电脑正在使用麦克风";
            case CALL: return "设备通话中";
            default: return "麦克风待机";
        }
    }

    static String subtitle(MicState.Phase phase) {
        switch (phase) {
            case PREPARING: return "正在确认采集条件";
            case WAITING: return "电脑已请求 · 等待蓝牙";
            case CONNECTING: return "准备采集通道";
            case STREAMING: return "正在聆听 · 电脑采集中";
            case CALL: return "设备通话优先 · 已暂停采集";
            default: return "电脑可随时唤醒";
        }
    }

    private static int accent(MicState.Phase phase) {
        switch (phase) {
            case STREAMING: return 0xFF68FFE0;
            case CALL: return 0xFFFF9A9A;
            case WAITING: return 0xFF79B8FF;
            case CONNECTING: return 0xFFE2A4FF;
            case PREPARING: return 0xFFFFD27C;
            default: return 0xFFB7C8E3;
        }
    }

    @Override protected void onDraw(Canvas canvas) {
        MicState.Phase phase = MicService.state.phase();
        if (previous != phase) {
            setContentDescription(label(phase) + "，" + subtitle(phase));
            previous = phase;
        }
        long now = System.nanoTime();
        float dt = lastFrame == 0 ? .033f : Math.min(.08f, Math.max(.001f, (now - lastFrame) * 1e-9f));
        lastFrame = now;
        boolean live = phase == MicState.Phase.STREAMING;
        boolean call = phase == MicState.Phase.CALL;
        boolean animate = ValueAnimator.areAnimatorsEnabled();
        if (animate) seconds = (seconds + dt) % 3600f;
        float target = live ? Math.min(1f, Math.max(0f, (MicService.mic.level() + 58f) / 46f)) : 0f;
        if (animate) level += (target - level) * Math.min(1f, dt * (target > level ? 18f : 5f));
        else level = 0;
        int color = accent(phase);

        float scale = Math.min(getWidth() / DESIGN_W, getHeight() / DESIGN_H);
        float left = (getWidth() - DESIGN_W * scale) * .5f;
        float top = (getHeight() - DESIGN_H * scale) * .5f;
        canvas.save();
        canvas.translate(left, top);
        canvas.scale(scale, scale);

        glass.setShader(glassShader);
        canvas.drawRoundRect(1, 1, DESIGN_W - 1, DESIGN_H - 1, 56, 56, glass);
        glass.setShader(null);
        outline.setColor((color & 0x00FFFFFF) | 0xA0000000);
        outline.setStrokeWidth(1.5f);
        canvas.drawRoundRect(1, 1, DESIGN_W - 1, DESIGN_H - 1, 56, 56, outline);

        canvas.save();
        canvas.translate(58, 56);
        drawSphere(canvas, live, call, color);
        canvas.restore();

        drawText(canvas, label(phase), subtitle(phase), color);
        drawWave(canvas, phase, color);
        canvas.restore();
        if (isShown() && getWindowVisibility() == VISIBLE)
            postInvalidateDelayed(!animate ? 300 : live ? 33 : 60);
    }

    private void drawText(Canvas canvas, String title, String detail, int color) {
        text.setColor(Color.WHITE);
        text.setTextSize(22);
        while (text.measureText(title) > 205 && text.getTextSize() > 15) text.setTextSize(text.getTextSize() - 1);
        canvas.drawText(title, 105, 48, text);
        subtext.setColor(color);
        subtext.setTextSize(14);
        while (subtext.measureText(detail) > 205 && subtext.getTextSize() > 11) subtext.setTextSize(subtext.getTextSize() - 1);
        canvas.drawText(detail, 106, 76, subtext);
    }

    private void drawWave(Canvas canvas, MicState.Phase phase, int color) {
        boolean live = phase == MicState.Phase.STREAMING;
        boolean paused = phase == MicState.Phase.CALL || phase == MicState.Phase.STANDBY;
        wave.setColor(color);
        wave.setStrokeWidth(3.2f);
        for (int i = 0; i < 9; i++) {
            float sway = .5f + .5f * (float) Math.sin(seconds * (live ? 10.5f : 3.7f) - i * .72f);
            float height = paused ? 2f : live ? 4f + level * (7f + sway * 17f) : 4f + sway * 8f;
            float x = 323 + i * 8.5f;
            wavePath.reset();
            wavePath.moveTo(x, 56 - height);
            wavePath.lineTo(x, 56 + height);
            canvas.drawPath(wavePath, wave);
        }
    }

    private void drawSphere(Canvas canvas, boolean live, boolean call, int color) {
        orb.setShader(halo);
        canvas.drawCircle(0, 0, 47 + level * 6, orb);
        orb.setShader(null);
        float pulse = .97f + level * .13f + .025f * (float) Math.sin(seconds * 3.2f);
        canvas.save();
        canvas.scale(pulse, pulse);
        canvas.save();
        canvas.clipPath(clip);
        orb.setColor(call ? 0xFF5A274C : 0xFF163A83);
        canvas.drawCircle(0, 0, 31, orb);
        for (int i = 0; i < blobs.length; i++) {
            float angle = seconds * (live ? (i % 2 == 0 ? 1.7f : -.9f) : .55f) + i * 1.62f;
            float radius = 10 + (i % 2) * 8 + level * 5;
            canvas.save();
            canvas.translate(radius * (float) Math.cos(angle), radius * (float) Math.sin(angle));
            if (i == 3) canvas.scale(.62f, .62f);
            orb.setShader(blobs[i]);
            canvas.drawCircle(0, 0, 30, orb);
            canvas.restore();
        }
        orb.setShader(highlight);
        canvas.drawCircle(-7, -10, 25, orb);
        canvas.restore();
        orb.setShader(null);
        outline.setColor(0xCFFFFFFF);
        outline.setStrokeWidth(1.3f);
        canvas.drawCircle(0, 0, 31, outline);
        outline.setColor(color);
        outline.setStrokeWidth(2.4f);
        float ripple = 34 + level * 4 + 2 * (float) Math.sin(seconds * 2.7f);
        canvas.drawCircle(0, 0, ripple, outline);
        if (live) {
            outline.setColor(0x664BFFFF);
            outline.setStrokeWidth(1.4f);
            canvas.drawCircle(0, 0, ripple + 7 + 3 * (float) Math.sin(seconds * 2.7f), outline);
        }
        canvas.restore();
    }

    @Override protected void onDetachedFromWindow() {
        lastFrame = 0;
        super.onDetachedFromWindow();
    }
}
