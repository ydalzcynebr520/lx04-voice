package com.lx04.ai;

import android.content.Context;
import android.media.AudioManager;

/**
 * LX04 播放安全层：设备在最大音量播放时可能触发功放/内核重启。
 * 所有 AI 调音量与网易云音乐播放路径统一限制在安全上限内（媒体 70%、闹钟 65%、铃音 60% 等）。
 */
public final class SafeAudio {
    public static final int MAX_MEDIA_PCT = 70;
    public static final int MAX_ALARM_PCT = 65;
    public static final int MAX_RING_PCT = 60;
    public static final int MAX_CALL_PCT = 65;
    public static final int MAX_NOTIFICATION_PCT = 60;

    private SafeAudio() {}

    public static int capPercentFor(int stream) {
        switch (stream) {
            case AudioManager.STREAM_ALARM: return MAX_ALARM_PCT;
            case AudioManager.STREAM_RING: return MAX_RING_PCT;
            case AudioManager.STREAM_VOICE_CALL: return MAX_CALL_PCT;
            case AudioManager.STREAM_NOTIFICATION: return MAX_NOTIFICATION_PCT;
            case AudioManager.STREAM_MUSIC:
            default: return MAX_MEDIA_PCT;
        }
    }

    static int ceiling(int stream, int max) {
        return (int) (Math.max(0, max) * (long) capPercentFor(stream) / 100);
    }

    /** Clamp one stream to its safe ceiling. @return true if it was lowered. */
    public static boolean capStream(Context ctx, int stream) {
        if (ctx == null) return false;
        try {
            AudioManager am = (AudioManager) ctx.getApplicationContext().getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return false;
            int max = am.getStreamMaxVolume(stream);
            if (max <= 0) return false;
            int cap = ceiling(stream, max);
            int cur = am.getStreamVolume(stream);
            if (cur > cap) {
                am.setStreamVolume(stream, cap, 0);
                DiagLog.i("DaAiAudio", "safe volume cap stream=" + stream + " " + cur + "->" + cap + "/" + max);
                return true;
            }
        } catch (Throwable ignored) {}
        return false;
    }

    /** Cap every user playback stream. Cheap and idempotent. */
    public static void enforceAll(Context ctx) {
        if (ctx == null) return;
        capStream(ctx, AudioManager.STREAM_MUSIC);
        capStream(ctx, AudioManager.STREAM_ALARM);
        capStream(ctx, AudioManager.STREAM_RING);
        capStream(ctx, AudioManager.STREAM_VOICE_CALL);
        capStream(ctx, AudioManager.STREAM_NOTIFICATION);
    }
}
