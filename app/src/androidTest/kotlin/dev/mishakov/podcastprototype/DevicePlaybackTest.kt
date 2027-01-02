// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype

import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream
import java.net.HttpURLConnection
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.PI
import kotlin.math.sin
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith

/** Runs only on a disposable Android emulator. No real feed, account or media file. */
@RunWith(AndroidJUnit4::class)
class DevicePlaybackTest {
    @org.junit.Before fun allowNotificationsOnTestDevice() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        if (android.os.Build.VERSION.SDK_INT >= 33)
            instrumentation.uiAutomation.grantRuntimePermission(instrumentation.targetContext.packageName,
                android.Manifest.permission.POST_NOTIFICATIONS)
    }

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
                assertTrue(views(root).first { it.contentDescription == "Добавить подкаст" }.performClick())
                val sheet = android.view.inspector.WindowInspector.getGlobalWindowViews().first {
                    views(it).filterIsInstance<EditText>().any { field -> field.hint == "https://…" }
                }
                views(sheet).filterIsInstance<EditText>().single().setText("http://example.invalid/feed")
                val button = views(sheet).filterIsInstance<TextView>().first { it.isClickable && it.text.toString() == "Добавить подкаст" }
                assertTrue(button.performClick())
                assertTrue(views(sheet).filterIsInstance<TextView>().any {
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

    @Test fun largeCompressedRssUsesAndroidSaxAndDoesNotOpenEnclosures() {
        val feed = "https://fixture.invalid/large.xml"
        val track = "https://fixture.invalid/1.mp3"
        val requests = AtomicInteger()
        val payload = ByteArrayOutputStream().also { bytes ->
            GZIPOutputStream(bytes).use { zip ->
                zip.write(("<rss version='2.0'><channel><title>Fixture</title>" +
                    "<item><title>Only audio metadata</title><enclosure type='audio/mpeg' url='$track'/></item>").toByteArray())
                val chunk = ByteArray(16 * 1024) { 'x'.code.toByte() }
                val prefix = "<extra><![CDATA[".toByteArray()
                val suffix = "]]></extra>".toByteArray()
                repeat(640) { zip.write(prefix); zip.write(chunk); zip.write(suffix) }
                zip.write("</channel></rss>".toByteArray())
            }
        }.toByteArray()
        val transport = Transport(Transport.Connector { url ->
            assertEquals(feed, url.toString())
            requests.incrementAndGet()
            object : HttpURLConnection(url) {
                override fun getResponseCode() = 200
                override fun getContentType() = "application/rss+xml"
                override fun getContentEncoding() = "gzip"
                override fun getContentLengthLong() = payload.size.toLong()
                override fun getInputStream() = ByteArrayInputStream(payload)
                override fun connect() = Unit
                override fun disconnect() = Unit
                override fun usingProxy() = false
            }
        })
        assertEquals(track, transport.feed(feed).episodes.single().audio)
        assertEquals(1, requests.get())
    }

    @Test fun anUnavailableAutoNextFileNeverStartsNetwork() {
        val hits = AtomicInteger()
        val net = Transport(Transport.Connector {
            hits.incrementAndGet()
            error("An automatic local continuation cannot use the network")
        })
        val completed = CountDownLatch(1)
        val failure = AtomicReference<String?>()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        lateinit var engine: AndroidEngine
        try {
            instrumentation.runOnMainSync {
                engine = AndroidEngine(net, localCopy = { null }, allowNetworkFallback = false)
                engine.prepare("https://example.invalid/missing.wav", object : Playback.Events {
                    override fun prepared(durationMs: Int) { completed.countDown() }
                    override fun tick(positionMs: Int, durationMs: Int) = Unit
                    override fun finished() = Unit
                    override fun failed(reason: String) {
                        failure.set(reason)
                        completed.countDown()
                    }
                })
            }
            assertTrue("Missing local file did not resolve promptly", completed.await(10, TimeUnit.SECONDS))
            assertEquals(DOWNLOAD_MISSING, failure.get())
            assertEquals(0, hits.get())
        } finally {
            instrumentation.runOnMainSync { engine.shutdown() }
        }
    }

    @Test fun explicitDownloadPlaysOfflineAndSpeedAndPositionSurviveReopen() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0)
        val feed = "https://example.invalid/offline.xml"
        val track = "https://example.invalid/offline.wav"
        val episode = Podcast.Episode(feed, "Synthetic", "Offline sample", track, 5, 0L, "Text only")
        val bytes = wav()
        val copies = AtomicInteger()
        val fixture = Transport(Transport.Connector { url ->
            check(url.toString() == track)
            copies.incrementAndGet()
            object : HttpURLConnection(url) {
                override fun getResponseCode() = 200
                override fun getContentType() = "audio/wav"
                override fun getContentLengthLong() = bytes.size.toLong()
                override fun getInputStream() = ByteArrayInputStream(bytes)
                override fun connect() = Unit
                override fun disconnect() = Unit
                override fun usingProxy() = false
            }
        })
        val preferences = context.getSharedPreferences("playback", android.content.Context.MODE_PRIVATE)
        val previousSpeed = preferences.getInt("speed10", -1)
        val downloads = EpisodeDownloads.get(context)
        assertEquals(TransferMode.NONE, downloads.view(episode).mode)
        Library(context).use {
            assertTrue("Use a disposable profile", it.load().shows.isEmpty())
            it.save(Podcast(feed, episode.show, listOf(episode)), false)
        }
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                fun await(label: String, predicate: (MainActivity) -> Boolean) {
                    val end = SystemClock.elapsedRealtime() + 20_000
                    while (SystemClock.elapsedRealtime() < end) {
                        var found = false
                        scenario.onActivity { found = predicate(it) }
                        if (found) return
                        SystemClock.sleep(60)
                    }
                    fail(label)
                }

                await("Library did not open") { it.ready }
                scenario.onActivity { app ->
                    val root = requireNotNull(app.findViewById<View>(android.R.id.content))
                    assertTrue(views(root).any { it.contentDescription == "Настройки" })
                    assertFalse(app.player.playing)
                    app.requestDownload(episode, fixture)
                    app.requestDownload(episode, fixture)
                }
                await("Foreground download never finished") { downloads.view(episode).mode == TransferMode.READY }
                assertEquals(1, copies.get())
                assertArrayEquals(bytes, downloads.offline(episode)?.readBytes())
                scenario.onActivity { app ->
                    app.downloaded()
                    val root = requireNotNull(app.findViewById<View>(android.R.id.content))
                    assertTrue(views(root).filterIsInstance<TextView>().any { it.text == "Скачанные выпуски · 1" })
                    app.player.setSpeed(10)
                    app.play(episode) // the actual feed/media host is deliberately nonexistent
                }
                await("The platform decoder did not play from the private file") {
                    it.player.error == null && it.player.playing && it.player.position > 250
                }
                scenario.onActivity { app ->
                    app.player.pause()
                    app.player.seek(1700L)
                    app.player.setSpeed(25)
                    assertEquals(1700, app.player.position)
                    assertFalse(app.player.playing)
                }
                scenario.recreate()
                await("Position and speed were not restored without autoplay") { app ->
                    app.ready && episode.same(app.player.episode) && app.player.speedTenths == 25 &&
                        app.player.position == 1700 && !app.player.playing
                }
                scenario.onActivity { it.togglePlayback() }
                await("The resumed local MediaPlayer could not play at the stored 2.5× speed") {
                    it.player.error == null && it.player.playing && it.player.position > 2000
                }
                assertEquals(1, copies.get())
                scenario.onActivity { app ->
                    app.player.pause()
                    app.player.seek(1700L)
                    downloads.delete(episode)
                    assertNull(downloads.offline(episode))
                    assertEquals(1700, app.library.position(episode))
                    assertTrue(app.library.shows.containsKey(feed))
                }
            }
        } finally {
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            instrumentation.runOnMainSync {
                PlaybackRuntime.get(context).apply {
                    select(null, 0)
                    player.setSpeed(if (previousSpeed < 0) 10 else previousSpeed)
                }
            }
            downloads.delete(episode)
            Library(context).use { it.remove(feed) }
            val reset = preferences.edit()
            if (previousSpeed < 0) reset.remove("speed10") else reset.putInt("speed10", previousSpeed)
            assertTrue(reset.commit())
        }
    }
}
