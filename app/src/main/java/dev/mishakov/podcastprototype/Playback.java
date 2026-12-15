// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype;

/** Main-thread transport controls. A late decoder callback can never start a different episode. */
final class Playback {
    interface Events {
        void prepared(int durationMs);
        void tick(int positionMs, int durationMs);
        void finished();
        void failed(String reason);
    }

    interface Output {
        void prepare(String address, Events events);
        void start();
        void pause();
        void seek(int positionMs);
        void release();
    }

    interface Focus { boolean take(); void drop(); }
    interface Listener {
        void changed(boolean structural);
        void save(Podcast.Episode episode, int positionMs);
    }

    private final Output output;
    private final Focus focus;
    private final Listener listener;
    Podcast.Episode episode;
    int position, duration;
    boolean loading, playing;
    String error;
    private boolean ready;
    private int generation, saved;

    Playback(Output output, Focus focus, Listener listener) {
        this.output = output;
        this.focus = focus;
        this.listener = listener;
    }

    void select(Podcast.Episode ep, int offset) {
        if (episode != null) stop();
        episode = ep;
        error = null;
        duration = ep == null ? 0 : ep.seconds * 1000;
        saved = position = Math.max(0, offset);
        listener.changed(true);
    }

    void toggle() {
        if (episode == null) return;
        if (loading) { stop(); listener.changed(true); return; }
        if (playing) { pause(); return; }
        error = null;
        if (ready) { start(); return; }
        final int request = ++generation;
        loading = true;
        listener.changed(true);
        output.prepare(episode.audio, new Events() {
            @Override public void prepared(int durationMs) {
                if (request != generation || !loading) return;
                loading = false;
                ready = true;
                if (durationMs > 0) duration = durationMs;
                if (duration > 0 && position >= duration - 300) position = 0;
                if (position > 0) output.seek(position);
                start();
            }

            @Override public void tick(int now, int length) {
                if (request != generation || !playing) return;
                if (length > 0) duration = length;
                position = Math.max(0, now);
                if (Math.abs(position - saved) >= 5000) persist();
                listener.changed(false);
            }

            @Override public void finished() {
                if (request != generation) return;
                position = 0;
                stop();
                listener.changed(true);
            }

            @Override public void failed(String reason) {
                if (request != generation) return;
                stop();
                error = reason;
                listener.changed(true);
            }
        });
    }

    private void start() {
        if (!focus.take()) {
            error = Problem.BUSY;
            stop();
        } else {
            playing = true;
            output.start();
            persist();
        }
        listener.changed(true);
    }

    void pause() {
        if (loading) { stop(); listener.changed(true); return; }
        if (!playing) return;
        playing = false;
        output.pause();
        focus.drop();
        persist();
        listener.changed(true);
    }

    void seek(long value) {
        if (episode == null || loading) return;
        position = (int) Math.max(0L, Math.min(value, duration > 0 ? duration : Integer.MAX_VALUE));
        if (ready) output.seek(position);
        persist();
        listener.changed(false);
    }

    void stop() {
        generation++;
        if (ready || loading) output.release();
        if (playing) focus.drop();
        if (ready || loading || playing) persist();
        loading = ready = playing = false;
    }

    private void persist() {
        saved = position;
        if (episode != null) listener.save(episode, position);
    }
}
