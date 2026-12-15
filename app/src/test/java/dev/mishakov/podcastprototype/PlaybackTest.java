// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype;

import org.junit.Test;
import static org.junit.Assert.*;
import static dev.mishakov.podcastprototype.Samples.*;

public class PlaybackTest implements Playback.Output, Playback.Focus, Playback.Listener {
    private Playback.Events pending;
    private int saved, seeks, releases, drops, pauses, starts;
    private boolean focus = true;
    private final Playback playback = new Playback(this,this,this);
    private final Podcast.Episode ep = new Podcast.Episode(FEED,"Test","First",TRACK,180,0);
    @Override public void prepare(String url, Playback.Events callbacks) { pending = callbacks; }
    @Override public void start() { starts++; }
    @Override public void pause() { pauses++; }
    @Override public void seek(int ms) { seeks = ms; }
    @Override public void release() { releases++; }
    @Override public boolean take() { return focus; }
    @Override public void drop() { drops++; }
    @Override public void changed(boolean full) {}
    @Override public void save(Podcast.Episode episode, int ms) { saved = ms; }

    @Test public void resumeIsManualAndControlsAreBounded() {
        playback.select(ep,4000);
        assertNull(pending);
        assertFalse(playback.playing);
        playback.toggle();
        assertTrue(playback.loading);
        pending.prepared(100000);
        assertEquals(4000,seeks);
        assertTrue(playback.playing);
        pending.tick(12500,100000);
        assertEquals(12500,saved);
        playback.seek(playback.position-15000);
        assertEquals(0,seeks);
        playback.seek(30000);
        assertEquals(30000,seeks);
        playback.seek(200000L);
        assertEquals(100000,seeks);
        playback.toggle();
        assertEquals(1,pauses);
        assertEquals(1,drops);
        assertFalse(playback.playing);
        playback.toggle();
        assertEquals(2,starts);
        pending.finished();
        assertEquals(0,saved);
        assertFalse(playback.playing);
        assertEquals(1,releases);
    }

    @Test public void cancelAndChangeExcludeLateCallbacks() {
        playback.select(ep,0);
        playback.toggle();
        Playback.Events old = pending;
        playback.toggle();
        assertEquals(1,releases);
        old.prepared(2000);
        assertEquals(0,starts);
        playback.select(new Podcast.Episode(FEED,"Test","Next",TRACK+"?2",140,0),0);
        playback.toggle();
        pending.prepared(50000);
        old.failed("late");
        old.finished();
        old.tick(20000,23000);
        assertTrue(playback.playing);
        assertNull(playback.error);
        assertEquals(0,playback.position);
        playback.stop();
        pending.prepared(8000);
        assertFalse(playback.playing);
        assertEquals(1,starts);
    }

    @Test public void ignoresQueuedEndOfStreamAfterPauseAndDoesNotNotifyTwice() {
        java.util.List<Podcast.Episode> finished = new java.util.ArrayList<>();
        Playback current = new Playback(this,this,this,10,value -> kotlin.Unit.INSTANCE,
            episode -> { finished.add(episode); return false; });
        current.select(ep,1000);
        current.toggle();
        pending.prepared(100_000);
        pending.tick(6000,100_000);
        current.pause();
        pending.finished();
        assertTrue(finished.isEmpty());
        assertEquals(6000,saved);
        current.toggle();
        pending.finished();
        pending.finished();
        assertEquals(java.util.List.of(ep),finished);
        assertEquals(0,saved);
    }

    @Test public void handlesPlaybackErrorRetryAndLostFocus() {
        playback.select(ep,0);
        playback.toggle();
        pending.failed(Problem.AUDIO);
        assertEquals(Problem.AUDIO,playback.error);
        assertFalse(playback.playing);
        focus = false;
        playback.toggle();
        pending.prepared(5000);
        assertEquals(Problem.BUSY,playback.error);
        assertEquals(0,starts);
        focus = true;
        playback.toggle(); pending.prepared(100000);
        pending.tick(25000,100000);
        playback.pause();
        assertEquals(25000,saved);
        assertFalse(playback.playing);
    }
}
