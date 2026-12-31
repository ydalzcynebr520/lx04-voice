package com.lx04.mic;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.view.View;

/** 304 x 76 design grid. Reuse paths and shaders across frames on the LX04. */
final class VoiceOrb extends View {
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path clip = new Path();
    private final Shader[] blobs = {light(0xFF72FFE6, 0xFF047FFF),
            light(0xFFFAA5FF, 0xFF863AFF), light(0xFFFFFFFF, 0xFF16C8FF)};
    private final Shader halo = new RadialGradient(0, 0, 36, 0xCC4B96FF, 0x004B96FF, Shader.TileMode.CLAMP);
    private long lastFrame;
    private float level, seconds;
    private MicState.Phase previous;

    VoiceOrb(Context context) {
        super(context);
        paint.setStrokeCap(Paint.Cap.ROUND);
        clip.addCircle(0, 0, 23, Path.Direction.CW);
    }

    private static Shader light(int center, int edge) {
        return new RadialGradient(0, 0, 28, new int[]{center, edge, edge & 0xFFFFFF},
                new float[]{0, .48f, 1}, Shader.TileMode.CLAMP);
    }

    static String label(MicState.Phase phase) {
        switch (phase) {
            case PREPARING: return "准备麦克风";
            case WAITING: return "等待蓝牙连接";
            case CONNECTING: return "麦克风预热";
            case STREAMING: return "电脑采集中";
            case CALL: return "通话中 · 暂停";
            default: return "麦克风待机";
        }
    }

    @Override protected void onDraw(Canvas canvas) {
        MicState.Phase phase = MicService.state.phase();
        if (previous != phase) {
            setContentDescription(label(phase));
            previous = phase;
        }
        long now = System.nanoTime();
        float dt = lastFrame == 0 ? .033f : Math.min(.08f, (now - lastFrame) * 1e-9f);
        lastFrame = now;
        boolean live = phase == MicState.Phase.STREAMING;
        boolean idle = phase == MicState.Phase.STANDBY || phase == MicState.Phase.CALL;
        seconds = (seconds + dt) % 3600;
        float target = live ? Math.min(1, Math.max(0, (MicService.mic.level() + 58) / 46)) : 0;
        level += (target - level) * Math.min(1, dt * (target > level ? 16 : 6));
        int accent = live ? 0xFF6BFFDA : idle ? 0xFFB6C7DC : 0xFFFFD176;

        canvas.save();
        canvas.scale(getWidth() / 304f, getHeight() / 76f);
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(0xF5111829);
        canvas.drawRoundRect(1, 1, 303, 75, 37, 37, paint);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(1.7f);
        paint.setColor((accent & 0xFFFFFF) | 0x99000000);
        canvas.drawRoundRect(1, 1, 303, 75, 37, 37, paint);
        canvas.save();
        canvas.translate(41, 38);
        drawSphere(canvas, live, idle, accent);
        canvas.restore();

        paint.setStyle(Paint.Style.FILL);
        paint.setColor(0xFFFFFFFF);
        paint.setTypeface(Typeface.DEFAULT_BOLD);
        paint.setTextSize(21);
        canvas.drawText(label(phase), 82, 36, paint);
        paint.setColor(accent);
        paint.setTypeface(Typeface.DEFAULT);
        paint.setTextSize(14);
        canvas.drawText(live ? "PC   /   16 kHz" : idle ? "LX04   /   暂停采集" : "PC   /   正在连接", 83, 57, paint);

        paint.setStrokeWidth(4.2f);
        for (int i = 0; i < 9; i++) {
            float wave = .5f + .5f * (float) Math.sin(seconds * (live ? 11 : 4.6) - i * .86);
            float height = idle ? 1 : live ? 2 + level * (5 + wave * 14) : 2 + 7 * wave;
            float x = 226 + 7 * i;
            canvas.drawLine(x, 38 - height, x, 38 + height, paint);
        }
        canvas.restore();
        if (isShown()) postInvalidateDelayed(live ? 33 : 66);
    }

    private void drawSphere(Canvas canvas, boolean live, boolean idle, int accent) {
        paint.setStyle(Paint.Style.FILL);
        paint.setShader(halo);
        canvas.drawCircle(0, 0, 36, paint);
        paint.setShader(null);
        float pulse = .97f + .13f * level + .035f * (float) Math.sin(seconds * 3.2f);
        canvas.scale(pulse, pulse);
        canvas.save();
        canvas.clipPath(clip);
        paint.setColor(0xFF273B7A);
        canvas.drawCircle(0, 0, 23, paint);
        for (int i = 0; i < 3; i++) {
            float angle = seconds * (live ? 1.85f : .75f) * (i == 1 ? -.9f : 1f) + i * 2.1f;
            float radius = i == 2 ? 8 : 13 + level * 3;
            canvas.save();
            canvas.translate(radius * (float) Math.cos(angle), radius * (float) Math.sin(angle));
            if (i == 2) canvas.scale(.68f, .68f);
            paint.setShader(blobs[i]);
            canvas.drawCircle(0, 0, 28, paint);
            canvas.restore();
        }
        canvas.restore();
        paint.setShader(null);
        paint.setStyle(Paint.Style.STROKE);
        paint.setColor(0xBDFFFFFF);
        paint.setStrokeWidth(1.4f);
        canvas.drawCircle(0, 0, 23, paint);
        paint.setColor(accent);
        paint.setStrokeWidth(2.5f);
        if (live) canvas.drawCircle(0, 0, 28 + level * 1.5f, paint);
        else if (!idle) canvas.drawArc(-28, -28, 28, 28, seconds * 130, 115, false, paint);
        else canvas.drawCircle(0, 0, 27, paint);
    }
}
