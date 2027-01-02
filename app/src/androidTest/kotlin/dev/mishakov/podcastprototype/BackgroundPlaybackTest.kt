// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.PI
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith

/** Real emulator MediaPlayer, foreground service and system media controls; only local synthetic bytes. */
@RunWith(AndroidJUnit4::class)
class BackgroundPlaybackTest {
    @org.junit.Before fun allowNotificationsOnTestDevice() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        if (android.os.Build.VERSION.SDK_INT >= 33)
            instrumentation.uiAutomation.grantRuntimePermission(instrumentation.targetContext.packageName,
                android.Manifest.permission.POST_NOTIFICATIONS)
    }

    private val instrument = InstrumentationRegistry.getInstrumentation()
    private val context: Context get() = instrument.targetContext
    private val notifications get() = context.getSystemService(NotificationManager::class.java)
    private val power get() = context.getSystemService(PowerManager::class.java)

    private fun controls() = notifications.activeNotifications.singleOrNull {
        it.id == EpisodePlaybackService.NOTIFICATION
    }?.notification

    @Suppress("DEPRECATION")
    private fun token(status: Notification): MediaSession.Token? =
        status.extras.getParcelable(Notification.EXTRA_MEDIA_SESSION)

    private fun waitFor(message: String, predicate: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + 22_000
        while (SystemClock.elapsedRealtime() < end) {
            if (predicate()) return
            SystemClock.sleep(60)
        }
        fail(message)
    }

    private fun shell(command: String): String =
        ParcelFileDescriptor.AutoCloseInputStream(instrument.uiAutomation.executeShellCommand(command)).use {
            it.bufferedReader().readText()
        }

    private fun wake() {
        shell("input keyevent KEYCODE_WAKEUP")
        shell("wm dismiss-keyguard")
    }

    private fun playState(expected: Int) = controls()?.let(::token)?.let {
        MediaController(context, it).playbackState?.state
    } == expected

    private fun onMain(block: (PlaybackRuntime) -> Unit) {
        instrument.runOnMainSync { block(PlaybackRuntime.get(context)) }
    }

    private fun realPosition(): Int {
        var position = -1
        onMain { position = it.player.position }
        return position
    }

    private fun assertForegroundStatus(): Notification {
        val expectedActions = listOf("Назад на 15 секунд", "Пауза", "Вперёд на 30 секунд")
        // MediaSession playback state and the platform notification are applied independently.
        // Keep the exact action/title assertion, but wait for the playing notification to arrive.
        waitFor("Foreground playback notification did not expose the pause action") {
            controls()?.actions?.map { it.title.toString() } == expectedActions
        }
        val notification = requireNotNull(controls())
        assertTrue(notification.flags and Notification.FLAG_FOREGROUND_SERVICE != 0)
        assertEquals(expectedActions,
            notification.actions.map { it.title.toString() })
        assertEquals(Notification.CATEGORY_TRANSPORT, notification.category)
        assertEquals(Notification.VISIBILITY_PRIVATE, notification.visibility)
        return notification
    }

    private fun sample(): ByteArray {
        val rate = 8_000
        val count = rate * 90
        val pcm = ByteBuffer.allocate(44 + count * 2).order(ByteOrder.LITTLE_ENDIAN)
        pcm.put("RIFF".toByteArray()).putInt(36 + count * 2).put("WAVEfmt ".toByteArray())
        pcm.putInt(16).putShort(1).putShort(1).putInt(rate).putInt(rate * 2).putShort(2).putShort(16)
        pcm.put("data".toByteArray()).putInt(count * 2)
        repeat(count) { pcm.putShort((sin(2.0 * PI * 220 * it / rate) * 350).toInt().toShort()) }
        return pcm.array()
    }

    private fun transport(episode: Podcast.Episode, bytes: ByteArray, hits: AtomicInteger) =
        Transport(Transport.Connector { url ->
            check(url.toString() == episode.audio)
            hits.incrementAndGet()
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

    private fun episode(suffix: String) = Podcast.Episode("https://example.invalid/$suffix.xml",
        "CI synthetic", "Background $suffix", "https://example.invalid/$suffix.wav", 90, 1, "Synthetic audio")

    private inline fun useLibrary(block: (Library) -> Unit) {
        // SQLiteOpenHelper does not implement AutoCloseable on Android 28.
        val store = Library(context)
        try { block(store) } finally { store.close() }
    }

    private fun add(ep: Podcast.Episode) {
        assertTrue(context.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0)
        useLibrary { it.save(Podcast(ep.source, ep.show, listOf(ep)), false) }
    }

    private fun cleanup(ep: Podcast.Episode) {
        wake()
        onMain { it.select(null, 0); it.player.setSpeed(10) }
        waitFor("Audio service retained its notification after closing") { controls() == null }
        val applied = java.util.concurrent.CountDownLatch(1)
        onMain { it.disk.execute { applied.countDown() } }
        assertTrue(applied.await(8, java.util.concurrent.TimeUnit.SECONDS))
        EpisodeDownloads.get(context).delete(ep)
        useLibrary { it.remove(ep.source) }
    }

    @Test fun networkPlaybackSurvivesHomeSleepAndSystemControls() {
        val ep = episode("network")
        val hits = AtomicInteger()
        val synthetic = transport(ep, sample(), hits)
        add(ep)
        val manager = context.getSystemService(AudioManager::class.java)
        val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build())
            .setOnAudioFocusChangeListener { }
            .build()
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                waitFor("The app did not load") {
                    var ready = false
                    scenario.onActivity { ready = it.ready }
                    ready
                }
                assertEquals(0, hits.get())
                assertNull(controls())
                scenario.onActivity { app ->
                    app.audio.select(ep, 0)
                    app.player.setSpeed(10)
                    app.audio.toggle(synthetic) { app.startForegroundService(it) != null }
                }
                waitFor("No audio in the first foreground service") {
                    playState(PlaybackState.STATE_PLAYING) && realPosition() > 300
                }
                val controller = MediaController(context, requireNotNull(token(assertForegroundStatus())))
                assertEquals(ep.title, requireNotNull(controller.metadata).getString(MediaMetadata.METADATA_KEY_TITLE))
                assertTrue(hits.get() > 0)
                val previous = realPosition()
                shell("input keyevent KEYCODE_HOME")
                shell("input keyevent KEYCODE_SLEEP")
                waitFor("The display did not suspend") { !power.isInteractive }
                waitFor("The real remote-source MediaPlayer stopped when the display went off") {
                    playState(PlaybackState.STATE_PLAYING) && realPosition() > previous + 1200
                }
                assertForegroundStatus()

                controller.transportControls.seekTo(24_000)
                waitFor("System seek did not affect the player") { realPosition() in 24_100..27_000 }
                controller.transportControls.sendCustomAction(EpisodePlaybackService.BACK, null)
                waitFor("System rewind did not move back 15 s") { realPosition() in 9000..14_000 }
                controller.transportControls.sendCustomAction(EpisodePlaybackService.AHEAD, null)
                waitFor("System forward did not move 30 s") { realPosition() in 39_000..45_000 }

                val now = SystemClock.uptimeMillis()
                // Standard framework media keys used by headset mappings; no
                // physical Bluetooth device or app-specific test callback.
                assertTrue(controller.dispatchMediaButtonEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN,
                    KeyEvent.KEYCODE_MEDIA_PAUSE, 0)))
                controller.dispatchMediaButtonEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PAUSE, 0))
                waitFor("Headset-like Pause did not reach the service") { playState(PlaybackState.STATE_PAUSED) }
                val paused = realPosition()
                SystemClock.sleep(800)
                assertEquals(paused, realPosition())
                waitFor("Idle playback retained foreground priority") {
                    controls()?.flags?.and(Notification.FLAG_FOREGROUND_SERVICE) == 0
                }

                try {
                    waitFor("Paused notification did not switch to Play before resume") {
                        controls()?.actions?.map { it.title.toString() } ==
                            listOf("Назад на 15 секунд", "Воспроизвести", "Вперёд на 30 секунд")
                    }
                } catch (failure: AssertionError) {
                    val notice = controls()
                    val actions = notice?.actions?.map { "${it.title}#${it.actionIntent.creatorPackage}" }
                    val state = controller.playbackState
                    var runtimeState = ""
                    onMain {
                        runtimeState = "playing=${it.player.playing},loading=${it.player.loading},pending=${it.pending}"
                    }
                    throw AssertionError(
                        "Paused controls: flags=${notice?.flags}; actions=$actions; " +
                            "sessionState=${state?.state}; sessionActions=${state?.actions}; $runtimeState",
                        failure
                    )
                }
                assertTrue(controller.dispatchMediaButtonEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN,
                    KeyEvent.KEYCODE_MEDIA_PLAY, 0)))
                controller.dispatchMediaButtonEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PLAY, 0))
                waitFor("Media Play did not resume from a dark screen") {
                    playState(PlaybackState.STATE_PLAYING) && realPosition() > paused + 300
                }
                assertForegroundStatus()

                assertEquals(AudioManager.AUDIOFOCUS_REQUEST_GRANTED, manager.requestAudioFocus(focus))
                waitFor("Competing audio focus did not pause") { playState(PlaybackState.STATE_PAUSED) }
                manager.abandonAudioFocusRequest(focus)
                SystemClock.sleep(800)
                assertTrue("The last episode must not resume by itself", playState(PlaybackState.STATE_PAUSED))

                controller.transportControls.stop()
                waitFor("Stop did not remove the session notification") { controls() == null }
                onMain { assertFalse(it.player.playing || it.player.loading) }
                assertFalse(power.isInteractive)
            }
        } finally {
            manager.abandonAudioFocusRequest(focus)
            cleanup(ep)
        }
    }

    private fun buttons(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (i in 0 until view.childCount) yieldAll(buttons(view.getChildAt(i)))
    }

    @Test fun offlinePlaybackSurvivesDestroyedActivityAtSelectedSpeed() {
        val ep = episode("offline")
        val hits = AtomicInteger()
        val synthetic = transport(ep, sample(), hits)
        add(ep)
        val downloads = EpisodeDownloads.get(context)
        try {
            var scenario = ActivityScenario.launch(MainActivity::class.java)
            try {
                waitFor("Downloads UI did not become an interactive foreground window") {
                    var ready = false
                    scenario.onActivity { ready = it.ready && it.hasWindowFocus() }
                    ready && power.isInteractive
                }
                scenario.onActivity { app -> app.requestDownload(ep, synthetic) }
                try {
                    waitFor("The explicit private download failed") {
                        val status = downloads.view(ep)
                        if (status.mode == TransferMode.FAILED) fail("Private download refused: " + status.reason + "; transport hits=" + hits.get())
                        status.mode == TransferMode.READY
                    }
                } catch (e: AssertionError) {
                    throw AssertionError("Download status=" + downloads.view(ep) + "; hits=" + hits.get() +
                        "; interactive=" + power.isInteractive, e)
                }
                assertEquals(1, hits.get())
                assertNotNull(downloads.offline(ep))
                scenario.onActivity { app ->
                    app.downloaded()
                    val root = requireNotNull(app.findViewById<View>(android.R.id.content))
                    assertFalse(buttons(root).any { it.contentDescription == "Воспроизвести: " + ep.title })
                    val trash = buttons(root).first { it.contentDescription == "Удалить скачанное: " + ep.title }
                    assertTrue((trash.parent as View).performClick())
                    assertTrue(ep.same(app.preview) && !app.player.playing && !app.player.loading)
                    val play = buttons(root).first { it.contentDescription == "Воспроизвести: " + ep.title }
                    app.player.setSpeed(20)
                    assertTrue(play.performClick()) // Actual Downloads UI; its media URL cannot resolve.
                }
                waitFor("The downloaded file did not play") {
                    playState(PlaybackState.STATE_PLAYING) && realPosition() > 500
                }
                val controller = MediaController(context, requireNotNull(token(assertForegroundStatus())))
                assertEquals(2f, requireNotNull(controller.playbackState).playbackSpeed, 0.001f)
                val before = realPosition()
                scenario.close()
                shell("input keyevent KEYCODE_SLEEP")
                waitFor("Decoder did not advance at 2× with the Activity destroyed") {
                    !power.isInteractive && playState(PlaybackState.STATE_PLAYING) && realPosition() > before + 1700
                }
                wake()
                scenario = ActivityScenario.launch(MainActivity::class.java)
                waitFor("Reopened UI did not attach to the original audio") {
                    var playing = false
                    scenario.onActivity { app ->
                        playing = app.ready && app.player.playing && app.player.speedTenths == 20 &&
                            ep.same(app.player.episode) && app.player.position > before + 1700
                    }
                    playing
                }
                assertEquals(controller.sessionToken, token(assertForegroundStatus()))
                controller.transportControls.pause()
                waitFor("Pause from system controls not reflected in UI") { playState(PlaybackState.STATE_PAUSED) }
                assertEquals(1, hits.get()) // Only the explicit download hit the synthetic network.
            } finally {
                scenario.close()
            }
        } finally {
            cleanup(ep)
        }
    }
}
