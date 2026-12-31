package com.lx04.mic;

import android.app.NotificationManager;
import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioManager;
import android.media.SoundPool;
import android.os.SystemClock;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** Android 8.1's playback monitor skips PLAYER_TYPE_JAM_SOUNDPOOL on the tested LX04. */
final class CuePlayer {
    private static final String TAG = "lx04-mic";
    private static final long LOAD_WAIT_MS = 240;
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(
            r -> new Thread(r, "mic-cue"));
    private final MicCue cues = new MicCue();
    private final Context app;
    private volatile int revision;
    private volatile boolean closed;

    // Only the worker touches native resources, including during service teardown.
    private final Set<Integer> ready = new HashSet<>();
    private SoundPool pool;
    private int onSound, offSound, playing;

    CuePlayer(Context context) {
        app = context.getApplicationContext();
        worker.execute(this::prepare);
    }

    synchronized void edge(boolean start) {
        if (closed) return;
        long now = SystemClock.elapsedRealtime();
        long delay = cues.edge(start, now);
        if (delay < 0) return;
        int id = ++revision;
        worker.schedule(() -> play(start, id, now + delay + LOAD_WAIT_MS, true), delay, TimeUnit.MILLISECONDS);
    }

    synchronized void silence() {
        if (closed) return;
        revision++;
        worker.execute(this::stop);
    }

    synchronized void close() {
        if (closed) return;
        closed = true;
        revision++;
        worker.execute(this::release);
        worker.shutdown();
    }

    private void stop() {
        if (playing == 0) return;
        try { pool.stop(playing); } catch (RuntimeException ignored) {}
        playing = 0;
    }

    private void release() {
        stop();
        if (pool == null) return;
        try { pool.setOnLoadCompleteListener(null); } catch (RuntimeException ignored) {}
        try { pool.release(); } catch (RuntimeException ignored) {}
        pool = null;
        ready.clear();
        onSound = offSound = 0;
    }

    private boolean audible(AudioManager audio) {
        if (audio == null) return false;
        NotificationManager nm = app.getSystemService(NotificationManager.class);
        boolean interruptionsAllowed = nm != null
                && nm.getCurrentInterruptionFilter() == NotificationManager.INTERRUPTION_FILTER_ALL;
        boolean masterMuted = false;
        try {
            masterMuted = Boolean.TRUE.equals(AudioManager.class.getMethod("isMasterMute").invoke(audio));
        } catch (ReflectiveOperationException ignored) {
            // ROMs without master mute still enforce the media stream's own mute.
        }
        return MicCue.shouldPlay(audio.getMode() == AudioManager.MODE_NORMAL,
                MicService.state.call == MicState.Call.IDLE,
                audio.getRingerMode() == AudioManager.RINGER_MODE_NORMAL,
                audio.getStreamVolume(AudioManager.STREAM_MUSIC),
                audio.isStreamMute(AudioManager.STREAM_MUSIC), interruptionsAllowed, masterMuted);
    }

    private void prepare() {
        if (closed) return;
        try {
            if (pool == null) {
                pool = new SoundPool.Builder().setMaxStreams(1)
                        .setAudioAttributes(new AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                        .build();
                pool.setOnLoadCompleteListener(this::loaded);
            }
            if (onSound == 0 && !closed) onSound = load(true);
            if (offSound == 0 && !closed) offSound = load(false);
        } catch (RuntimeException e) {
            release();
            Log.w(TAG, "cue init failed");
        }
    }

    // The listener can run on the main looper, even before load() returns its sample ID.
    private synchronized void loaded(SoundPool source, int sound, int status) {
        if (closed) return;
        worker.execute(() -> {
            if (closed || pool != source || sound == 0 || (sound != onSound && sound != offSound)) return;
            if (status == 0) ready.add(sound);
            else {
                discard(sound);
                Log.w(TAG, "cue load failed status=" + status);
            }
        });
    }

    private void discard(int sound) {
        ready.remove(sound);
        if (sound == onSound) onSound = 0;
        if (sound == offSound) offSound = 0;
        try { pool.unload(sound); } catch (RuntimeException ignored) {}
    }

    private int load(boolean start) {
        File file = null;
        try {
            File cache = app.getCacheDir();
            if (cache == null) throw new IOException("cache unavailable");
            // A previous service instance may still be preparing its own files.
            file = File.createTempFile("mic-cue-", ".wav", cache);
            try (FileOutputStream stream = new FileOutputStream(file)) {
                stream.write(MicCue.wav(start));
            }
            // The local path overload opens the descriptor during load().
            int sound = pool.load(file.getAbsolutePath(), 1);
            if (sound > 0) return sound;
        } catch (IOException | RuntimeException ignored) {
            // Keep the other sample usable. Retry missing samples on a later edge.
        } finally {
            if (file != null && !file.delete()) Log.w(TAG, "cue cache cleanup failed");
        }
        Log.w(TAG, "cue load failed edge=" + (start ? "on" : "off"));
        return 0;
    }

    private void play(boolean start, int id, long deadline, boolean first) {
        if (closed || id != revision) return;
        try {
            if (first) {
                stop();
                if ((start ? onSound : offSound) == 0) prepare();
            }
            int sound = start ? onSound : offSound;
            long left = deadline - SystemClock.elapsedRealtime();
            if (sound == 0 || left < 0 || !ready.contains(sound)) {
                if (sound != 0 && left > 0) {
                    synchronized (this) {
                        if (!closed && id == revision)
                            worker.schedule(() -> play(start, id, deadline, false),
                                    Math.min(30, left), TimeUnit.MILLISECONDS);
                    }
                    return;
                }
                if (sound != 0 && !ready.contains(sound)) discard(sound);
                Log.i(TAG, "cue skipped reason=not-ready");
                return;
            }
            if (!audible(app.getSystemService(AudioManager.class)) || closed || id != revision) return;
            playing = pool.play(sound, 1f, 1f, 1, 0, 1f);
            if (playing > 0) {
                if (closed || id != revision) stop();
                else Log.i(TAG, "cue played edge=" + (start ? "on" : "off"));
            } else {
                Log.w(TAG, "cue skipped reason=play-failed");
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "cue skipped reason=unavailable");
        }
    }
}
