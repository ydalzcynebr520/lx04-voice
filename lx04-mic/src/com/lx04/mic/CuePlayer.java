package com.lx04.mic;

import android.app.NotificationManager;
import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.os.SystemClock;
import android.util.Log;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** Short local UI sounds. Never change volume, force SCO, or write to the PC stream. */
final class CuePlayer {
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(
            r -> new Thread(r, "mic-cue"));
    private final MicCue cues = new MicCue();
    private final Context app;
    private volatile int revision;

    CuePlayer(Context context) { app = context.getApplicationContext(); }

    void edge(boolean start) {
        long delay = cues.edge(start, SystemClock.elapsedRealtime());
        if (delay < 0) return;
        int id = ++revision;
        worker.schedule(() -> play(start, id), delay, TimeUnit.MILLISECONDS);
    }

    void close() {
        revision++;
        worker.shutdownNow();
    }

    private boolean audible(AudioManager audio) {
        if (audio == null || audio.getMode() != AudioManager.MODE_NORMAL || MicService.state.call != MicState.Call.IDLE
                || audio.getRingerMode() != AudioManager.RINGER_MODE_NORMAL
                || audio.getStreamVolume(AudioManager.STREAM_MUSIC) <= 0
                || audio.isStreamMute(AudioManager.STREAM_MUSIC)) return false;
        NotificationManager nm = app.getSystemService(NotificationManager.class);
        if (nm != null && nm.getCurrentInterruptionFilter() != NotificationManager.INTERRUPTION_FILTER_ALL)
            return false;
        try {
            return !Boolean.TRUE.equals(AudioManager.class.getMethod("isMasterMute").invoke(audio));
        } catch (ReflectiveOperationException ignored) {
            return true; // ROMs without master mute still enforce the media stream's own mute.
        }
    }

    private void play(boolean start, int id) {
        AudioManager audio = null;
        AudioFocusRequest focus = null;
        AudioTrack track = null;
        boolean granted = false;
        AtomicBoolean lost = new AtomicBoolean();
        try {
            if (id != revision) return;
            audio = app.getSystemService(AudioManager.class);
            if (!audible(audio)) return;
            AudioAttributes attr = new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build();
            short[] samples = MicCue.samples(start);
            track = new AudioTrack.Builder().setAudioAttributes(attr)
                    .setAudioFormat(new AudioFormat.Builder().setSampleRate(MicCue.RATE)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                    .setTransferMode(AudioTrack.MODE_STATIC).setBufferSizeInBytes(samples.length * 2).build();
            if (track.write(samples, 0, samples.length) != samples.length || id != revision) return;
            focus = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                    .setAudioAttributes(attr).setOnAudioFocusChangeListener(change -> {
                        if (change < 0) lost.set(true);
                    }).build();
            granted = audio.requestAudioFocus(focus) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
            if (!granted || lost.get() || id != revision || !audible(audio)) return;
            track.play();
            long end = SystemClock.elapsedRealtime() + MicCue.DURATION_MS + 90;
            while (!lost.get() && SystemClock.elapsedRealtime() < end
                    && track.getPlaybackHeadPosition() < samples.length) Thread.sleep(12);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException e) {
            Log.w("lx04-mic", "cue skipped", e);
        } finally {
            if (track != null) {
                try { track.stop(); } catch (RuntimeException ignored) {}
                try { track.release(); } catch (RuntimeException ignored) {}
            }
            if (granted) {
                try { audio.abandonAudioFocusRequest(focus); } catch (RuntimeException ignored) {}
            }
        }
    }
}
