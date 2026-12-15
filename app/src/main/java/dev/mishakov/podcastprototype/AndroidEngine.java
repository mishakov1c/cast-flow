// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaDataSource;
import android.media.MediaPlayer;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import java.io.IOException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/** Platform audio decoder, no embedded browser, external player, URL log, or disk cache. */
final class AndroidEngine implements Playback.Output {
    private static AudioAttributes speech() {
        return new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build();
    }

    static Playback.Focus focus(Context context, Runnable interrupted) {
        AudioManager audio = context.getSystemService(AudioManager.class);
        AudioFocusRequest request = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(speech())
                .setWillPauseWhenDucked(true)
                .setOnAudioFocusChangeListener(change -> {
                    if (change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT
                            || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK) interrupted.run();
                }, new Handler(Looper.getMainLooper())).build();
        return new Playback.Focus() {
            @Override public boolean take() {
                return audio != null && audio.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
            }
            @Override public void drop() { if (audio != null) audio.abandonAudioFocusRequest(request); }
        };
    }

    private final Transport network;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final HandlerThread thread = new HandlerThread("Podcast decoder");
    private final Handler codecs;
    private final ExecutorService reads = Executors.newFixedThreadPool(2);
    private Future<?> download;
    private volatile int generation;
    private MediaPlayer player;
    private MediaDataSource input;
    private Playback.Events events;
    private boolean active;
    private Runnable watchdog;

    AndroidEngine(Transport network) {
        this.network = network;
        thread.start();
        codecs = new Handler(thread.getLooper());
    }

    static MediaDataSource dataSource(Transport.Audio audio) {
        return new MediaDataSource() {
            @Override public int readAt(long pos, byte[] bytes, int off, int count) throws IOException {
                // A provider exception may contain a private URL. Never propagate it to platform logs.
                try { return audio.readAt(pos, bytes, off, count); }
                catch (Exception ex) { throw new IOException("Audio unavailable"); }
            }
            @Override public long getSize() { return audio.size(); }
            @Override public void close() { audio.close(); }
        };
    }

    @Override public void prepare(String address, Playback.Events target) {
        final int id = ++generation;
        watchdog = () -> { if (generation == id) target.failed(Problem.WAIT); };
        ui.postDelayed(watchdog, 50000);
        download = reads.submit(() -> {
            try {
                Transport.Audio stream = network.audio(address);
                if (generation != id || !codecs.post(() -> open(id, stream, target))) stream.close();
            } catch (Exception ex) {
                String reason = Problem.message(ex, Problem.AUDIO);
                ui.post(() -> target.failed(reason));
            }
        });
    }

    private void open(int id, Transport.Audio stream, Playback.Events target) {
        if (generation != id) { stream.close(); return; }
        events = target;
        input = dataSource(stream);
        try {
            player = new MediaPlayer();
            player.setAudioAttributes(speech());
            player.setOnPreparedListener(mp -> {
                if (generation != id || player != mp) return;
                try {
                    int length = mp.getDuration();
                    ui.post(() -> {
                        if (id == generation) {
                            ui.removeCallbacks(watchdog);
                            target.prepared(length);
                        }
                    });
                } catch (RuntimeException error) { fail(target); }
            });
            player.setOnCompletionListener(mp -> {
                if (id == generation && player == mp) { active = false; ui.post(target::finished); }
            });
            player.setOnErrorListener((mp, what, extra) -> {
                if (id == generation && player == mp) { active = false; fail(target); }
                return true;
            });
            player.setDataSource(input);
            player.prepareAsync();
        } catch (Exception error) { fail(target); }
    }

    private void fail(Playback.Events target) {
        if (target != null) ui.post(() -> target.failed(Problem.AUDIO));
    }

    private final Runnable progress = new Runnable() {
        @Override public void run() {
            if (player == null || !active) return;
            Playback.Events target = events;
            try {
                int position = player.getCurrentPosition(), duration = player.getDuration();
                ui.post(() -> target.tick(position, duration));
                codecs.postDelayed(this, 500);
            } catch (RuntimeException ex) { fail(target); }
        }
    };

    private void command(Runnable work) {
        int id = generation;
        codecs.post(() -> {
            if (id != generation || player == null) return;
            try { work.run(); } catch (RuntimeException ex) { fail(events); }
        });
    }

    @Override public void start() {
        command(() -> {
            player.start();
            active = true;
            codecs.removeCallbacks(progress);
            codecs.postDelayed(progress, 250);
        });
    }

    @Override public void pause() {
        command(() -> { active = false; codecs.removeCallbacks(progress); player.pause(); });
    }

    @Override public void seek(int positionMs) {
        command(() -> player.seekTo(positionMs, MediaPlayer.SEEK_CLOSEST));
    }

    @Override public void release() {
        ++generation;
        if (watchdog != null) ui.removeCallbacks(watchdog);
        if (download != null) download.cancel(true);
        codecs.post(() -> {
            active = false;
            codecs.removeCallbacks(progress);
            if (player != null) player.release();
            if (input != null) try { input.close(); } catch (IOException ignored) { }
            player = null;
            input = null;
            events = null;
        });
    }

    void shutdown() {
        release();
        reads.shutdownNow();
        thread.quitSafely();
    }
}
