// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype

import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.PI
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Runs only on a disposable Android emulator. No real feed, account or media file. */
@RunWith(AndroidJUnit4::class)
class DevicePlaybackTest {
    private fun views(root: View): Sequence<View> = sequence {
        yield(root)
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) yieldAll(views(root.getChildAt(i)))
        }
    }

    @Test
    fun launcherStartsEmptyAndRejectsUnencryptedAddress() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val deadline = SystemClock.elapsedRealtime() + 10_000
            var ready = false
            while (!ready && SystemClock.elapsedRealtime() < deadline) {
                scenario.onActivity { ready = it.ready }
                if (!ready) SystemClock.sleep(50)
            }
            assertTrue("Library was not ready", ready)
            scenario.onActivity { app ->
                val root = requireNotNull(app.findViewById<View>(android.R.id.content))
                assertTrue(app.library.shows.isEmpty())
                assertFalse(app.player.playing)
                views(root).filterIsInstance<EditText>().single().setText("http://example.invalid/feed")
                val button = views(root).filterIsInstance<TextView>().first { it.text.toString() == "Добавить подкаст" }
                assertTrue(button.performClick())
                assertTrue(views(root).filterIsInstance<TextView>().any {
                    it.visibility == View.VISIBLE && it.text.toString() == Problem.LINK
                })
                assertTrue(app.library.shows.isEmpty())
            }
        }
    }

    // Five seconds of quiet mono PCM. A real platform extractor must recognize
    // the RIFF header, obtain bytes via the app and advance playback position.
    private fun wav(): ByteArray {
        val rate = 16_000
        val samples = rate * 5
        val pcm = ByteBuffer.allocate(44 + samples * 2).order(ByteOrder.LITTLE_ENDIAN)
        pcm.put("RIFF".toByteArray()).putInt(36 + samples * 2).put("WAVEfmt ".toByteArray())
        pcm.putInt(16).putShort(1).putShort(1).putInt(rate).putInt(rate * 2).putShort(2).putShort(16)
        pcm.put("data".toByteArray()).putInt(samples * 2)
        repeat(samples) { pcm.putShort((sin(2.0 * PI * 220 * it / rate) * 400).toInt().toShort()) }
        return pcm.array()
    }

    @Test
    fun syntheticRssToAndroidDecoderAndForegroundControls() {
        val feed = "https://example.invalid/feed.xml"
        val track = "https://example.invalid/test.wav"
        val xml = "<rss version='2.0'><channel><title>Test</title><item><title>PCM</title>" +
            "<enclosure type='audio/wav' url='$track'/></item></channel></rss>"
        val sample = wav()
        val audioRequests = AtomicInteger()
        val net = Transport(Transport.Connector { url ->
            val media = url.toString() == track
            check(media || url.toString() == feed)
            if (media) audioRequests.incrementAndGet()
            val bytes = if (media) sample else xml.toByteArray()
            object : HttpURLConnection(url) {
                override fun getResponseCode() = 200
                override fun getContentType() = if (media) "audio/wav" else "application/rss+xml"
                override fun getContentLengthLong() = bytes.size.toLong()
                override fun getInputStream() = ByteArrayInputStream(bytes)
                override fun connect() = Unit
                override fun disconnect() = Unit
                override fun usingProxy() = false
            }
        })
        val ep = net.feed(feed).episodes.single()
        assertEquals(track, ep.audio)
        assertEquals(0, audioRequests.get())
        val advanced = CountDownLatch(1)
        val ended = CountDownLatch(1)
        val error = AtomicReference<String?>()
        val saved = AtomicInteger(-1)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var engine: AndroidEngine
            lateinit var player: Playback
            try {
                scenario.onActivity { app ->
                    engine = AndroidEngine(net)
                    player = Playback(engine, AndroidEngine.focus(app) { player.pause() }, object : Playback.Listener {
                        override fun changed(structural: Boolean) {
                            player.error?.let {
                                error.set(it)
                                advanced.countDown()
                                ended.countDown()
                            }
                            if (player.playing && player.position > 0) advanced.countDown()
                            if (advanced.count == 0L && !player.playing && !player.loading && player.position == 0) {
                                ended.countDown()
                            }
                        }

                        override fun save(episode: Podcast.Episode, positionMs: Int) {
                            saved.set(positionMs)
                        }
                    })
                    player.select(ep, 0)
                    assertFalse(player.playing)
                    player.toggle()
                }
                assertTrue("No decoder progress", advanced.await(25, TimeUnit.SECONDS))
                assertNull(error.get())
                assertTrue(audioRequests.get() > 0)
                scenario.onActivity {
                    assertNotNull(player.episode)
                    assertTrue(player.duration in 4800..5200)
                    assertTrue(player.position > 0)
                    player.pause()
                    assertFalse(player.playing)
                    player.seek(2500L)
                    assertEquals(2500, saved.get())
                    player.toggle()
                    assertTrue(player.playing)
                }
                assertTrue("Track did not finish", ended.await(15, TimeUnit.SECONDS))
                assertNull(error.get())
                assertEquals(0, saved.get())
                scenario.onActivity { assertFalse(player.playing) }
            } finally {
                scenario.onActivity {
                    player.stop()
                    engine.shutdown()
                }
            }
        }
    }
}
