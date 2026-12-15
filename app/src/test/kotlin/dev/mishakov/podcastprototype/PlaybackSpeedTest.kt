// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class PlaybackSpeedTest {
    private class Output : Playback.Output, Playback.VariableSpeed {
        val calls = mutableListOf<String>()
        lateinit var events: Playback.Events
        override fun prepare(address: String, events: Playback.Events) { this.events = events }
        override fun start() { calls.add("start") }
        override fun pause() { calls.add("pause") }
        override fun seek(positionMs: Int) { calls.add("seek:" + positionMs) }
        override fun release() { calls.add("release") }
        override fun speed(tenths: Int) { calls.add("speed:" + tenths) }
    }

    private val episode = Podcast.Episode("https://example.invalid/feed", "Show", "Episode",
        "https://example.invalid/audio", 120, 0)

    private val focus = object : Playback.Focus {
        override fun take() = true
        override fun drop() = Unit
    }

    private val listener = object : Playback.Listener {
        override fun changed(structural: Boolean) = Unit
        override fun save(episode: Podcast.Episode, positionMs: Int) = Unit
    }

    @Test fun speedPersistsIntegerStepsAndNeverStartsWhilePaused() {
        val applied = mutableListOf<Int>()
        val out = Output()
        val p = Playback(out, focus, listener, initialSpeed = 10, saveSpeed = { applied.add(it) })
        p.select(episode, 10_000)
        for (n in 11..25) p.setSpeed(n)
        p.setSpeed(26)
        p.setSpeed(9)
        assertEquals((11..25).toList(), applied)
        assertFalse(p.playing)
        assertEquals(emptyList<String>(), out.calls)

        p.toggle()
        out.events.prepared(120_000)
        assertEquals(listOf("seek:10000", "speed:25", "start"), out.calls)
        p.setSpeed(24)
        assertEquals(10_000, p.position)
        p.pause()
        p.setSpeed(10)
        assertFalse(p.playing)
        assertEquals(listOf("speed:24", "pause"), out.calls.takeLast(2))
        p.toggle()
        assertEquals(listOf("speed:10", "start"), out.calls.takeLast(2))
    }

    @Test fun loadedPreferenceAppliedOnEveryPrepareAndInvalidPreferenceDefaults() {
        val out = Output()
        val previous = Playback(out, focus, listener, initialSpeed = 22)
        previous.select(episode, 7000)
        previous.toggle()
        out.events.prepared(120_000)
        out.events.tick(9000, 120_000)
        previous.stop()
        assertEquals(9000, previous.position)
        previous.toggle()
        out.events.prepared(120_000)
        assertEquals(listOf("seek:9000", "speed:22", "start"), out.calls.takeLast(3))
        assertEquals(10, Playback(Output(), focus, listener, initialSpeed = 26).speedTenths)
    }
}
