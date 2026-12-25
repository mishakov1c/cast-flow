// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype

import android.graphics.Bitmap
import android.graphics.Rect
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.View
import android.view.MotionEvent
import android.widget.TextView
import android.view.ViewGroup
import android.widget.ScrollView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class EpisodeDownloadDeviceTest {
    private val probe = InstrumentationRegistry.getInstrumentation()
    private val context get() = probe.targetContext
    private fun visible(view: View): Sequence<View> = sequence {
        if (view.visibility != View.VISIBLE) return@sequence
        yield(view)
        if (view is ViewGroup) for (i in 0 until view.childCount) yieldAll(visible(view.getChildAt(i)))
    }
    private fun nodes(app: MainActivity) = visible(app.window.decorView)
    private fun click(app: MainActivity, description: String) {
        val views = nodes(app).toList()
        val node = views.firstOrNull { it.contentDescription == description }
            ?: error("Missing action $description; visible descriptions=" + views.mapNotNull { it.contentDescription })
        assertTrue(node.performClick())
    }
    private fun action(app: MainActivity) = nodes(app).filterIsInstance<EpisodeDownloadAction>().single()
    private fun waitFor(scenario: ActivityScenario<MainActivity>, message: String, condition: (MainActivity) -> Boolean) {
        val end = SystemClock.elapsedRealtime() + 20_000
        while (SystemClock.elapsedRealtime() < end) {
            var okay = false
            scenario.onActivity { okay = condition(it) }
            if (okay) return
            SystemClock.sleep(40)
        }
        fail(message)
    }
    private fun wav(seconds: Int): ByteArray =
        ByteBuffer.allocate(44 + 8000 * seconds * 2).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()); putInt(capacity() - 8); put("WAVEfmt ".toByteArray())
            putInt(16); putShort(1); putShort(1); putInt(8000); putInt(16000); putShort(2); putShort(16)
            put("data".toByteArray()); putInt(capacity() - 44)
        }.array()

    @Test fun actualEpisodeActionsAndNativeScreens() {
        val variant = InstrumentationRegistry.getArguments().getString("episodeVariant") ?: return
        check(variant in setOf("320-dark", "320-light", "430-dark", "430-light", "320-dark-large"))
        ParcelFileDescriptor.AutoCloseInputStream(probe.uiAutomation.executeShellCommand("getprop ro.kernel.qemu")).use {
            assertEquals("1", it.bufferedReader().readText().trim())
        }
        val source = "https://example.invalid/ac021.xml"
        val show = "Подкаст — длинное название из нескольких слов"
        val playing = Podcast.Episode(source, show, "Выпуск 0 — проверяем плеер",
            "https://example.invalid/ac021-playing.wav", 90, 1768000000000L, "Локальный тестовый звук.")
        val selected = Podcast.Episode(source, show, "Выпуск 7 — проверяем длинное название на экране",
            "https://example.invalid/ac021-selected.wav", 20, 1768600000000L,
            "Идём вдоль набережной, слушаем ночной город и узнаём, как записывают звуки улиц. ".repeat(25))
        Library(context).use {
            assertTrue(it.load().shows.isEmpty())
            it.save(Podcast(source, show, listOf(playing, selected)), false)
        }
        val downloads = EpisodeDownloads.get(context)
        val selectedBytes = wav(20)
        val playingBytes = wav(90)
        val calls = AtomicInteger()
        val release = AtomicBoolean(false)
        var behavior = "known"
        val transport = Transport { url ->
            val forPlaying = url.toString() == playing.audio
            check(forPlaying || url.toString() == selected.audio)
            val data = if (forPlaying) playingBytes else selectedBytes
            val mode = if (forPlaying) "plain" else behavior.also { calls.incrementAndGet() }
            object : HttpURLConnection(url) {
                override fun getResponseCode() = if (mode == "failed") 503 else 200
                override fun getContentType() = "audio/wav"
                override fun getContentLengthLong() = if (mode == "unknown") -1L else data.size.toLong()
                override fun getInputStream(): InputStream {
                    if (mode == "plain") return ByteArrayInputStream(data)
                    return object : ByteArrayInputStream(data) {
                        override fun read(b: ByteArray, off: Int, len: Int): Int {
                            if (pos >= 2 * 65536) {
                                val end = SystemClock.elapsedRealtime() + 18_000L
                                while (!release.get() && SystemClock.elapsedRealtime() < end) Thread.sleep(30)
                            } else if (pos > 0) Thread.sleep(620)
                            return super.read(b, off, len)
                        }
                    }
                }
                override fun connect() = Unit
                override fun disconnect() = Unit
                override fun usingProxy() = false
            }
        }
        assertTrue(downloads.enqueue(playing, transport))
        downloads.run(requireNotNull(downloads.next())) {}
        assertEquals(TransferMode.READY, downloads.view(playing).mode)
        fun shot(name: String) {
            probe.waitForIdleSync()
            SystemClock.sleep(120)
            val image = requireNotNull(probe.uiAutomation.takeScreenshot())
            try {
                File(requireNotNull(context.getExternalFilesDir("ac021-episode-screens")), "$variant-$name.png")
                    .outputStream().use { assertTrue(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            } finally { image.recycle() }
        }
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                waitFor(scenario, "Library did not launch") { it.ready }
                scenario.onActivity { app ->
                    MainActivity::class.java.getDeclaredField("transport").apply {
                        isAccessible = true
                        set(app, transport)
                    }
                    click(app, "Загрузки")
                    val bin = nodes(app).first { it.contentDescription == "Удалить скачанное: " + playing.title }
                    assertTrue((bin.parent as View).performClick())
                    assertEquals("Скачано", action(app).contentDescription)
                    click(app, "Воспроизвести: " + playing.title)
                    app.goBack()
                }
                waitFor(scenario, "Offline playback did not start") { it.player.playing && playing.same(it.player.episode) }
                scenario.onActivity { app ->
                    click(app, "Лента")
                    val menu = nodes(app).first { it.contentDescription == "Действия выпуска: " + selected.title }
                    assertTrue((menu.parent as View).performClick())
                    assertTrue(selected.same(app.preview))
                }
                probe.waitForIdleSync()
                lateinit var original: EpisodeDownloadAction
                scenario.onActivity { app ->
                    val d = Design(app)
                    original = action(app)
                    val row = original.parent as ViewGroup
                    val play = row.getChildAt(0)
                    val share = row.getChildAt(2)
                    assertEquals(3, row.childCount)
                    assertEquals(d.dp(48), original.width)
                    assertEquals(d.dp(48), original.height)
                    assertEquals(original.left, play.right)
                    assertEquals(original.right, share.left)
                    assertEquals(original.top, share.top)
                    assertEquals(original.top, play.top)
                    assertEquals(d.dp(48), share.width)
                    assertTrue(play.width >= d.dp(48))
                    assertEquals("Скачать выпуск", original.contentDescription)
                    row.requestRectangleOnScreen(Rect(0, 0, row.width, row.height), true)
                }
                shot("none")
                // Queue can be canceled directly while waiting; it must not start playback or delete.
                scenario.onActivity { assertTrue(downloads.enqueue(selected, transport)) }
                waitFor(scenario, "Queued state not bound") { action(it).contentDescription.contains("В очереди") }
                shot("queued")
                scenario.onActivity { assertTrue(action(it).performClick()) }
                waitFor(scenario, "Queue was not canceled") { downloads.view(selected).mode == TransferMode.NONE }
                // Actual edge tap outside the visible 32dp circle and inside its 48dp zone.
                val hit = Rect()
                scenario.onActivity { app ->
                    assertTrue(action(app).getGlobalVisibleRect(hit))
                    assertEquals(Design(app).dp(48), hit.width())
                    assertEquals(Design(app).dp(48), hit.height())
                }
                val down = SystemClock.uptimeMillis()
                for (kind in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                    val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), kind,
                        hit.left + 3f, hit.exactCenterY(), 0)
                    try { probe.sendPointerSync(event) } finally { event.recycle() }
                }
                waitFor(scenario, "Known-size progress did not arrive") {
                    action(it).contentDescription.contains("40%") && downloads.view(selected).bytes >= 131072
                }
                scenario.onActivity { assertSame(original, action(it)); assertTrue(it.player.playing) }
                shot("progress")
                scenario.onActivity { assertTrue(action(it).performClick()) }
                release.set(true)
                waitFor(scenario, "Active cancellation failed") { downloads.view(selected).mode == TransferMode.NONE }
                scenario.onActivity { app ->
                    behavior = "failed"
                    assertTrue(action(app).performClick())
                }
                waitFor(scenario, "Failure did not bind") { action(it).contentDescription.startsWith("Повторить загрузку") }
                shot("failed")
                release.set(false)
                scenario.onActivity {
                    behavior = "unknown"
                    assertTrue(action(it).performClick())
                }
                waitFor(scenario, "Unknown-length real transfer did not arrive") {
                    downloads.view(selected).mode == TransferMode.DOWNLOADING &&
                        downloads.view(selected).bytes > 0 && downloads.view(selected).total < 0 &&
                        !action(it).contentDescription.contains("%")
                }
                shot("unknown")
                release.set(true)
                waitFor(scenario, "Completion did not bind") {
                    action(it).contentDescription == "Скачано" && downloads.view(selected).mode == TransferMode.READY
                }
                scenario.onActivity {
                    assertSame(original, action(it))
                    assertFalse(action(it).performClick())
                    assertArrayEquals(selectedBytes, requireNotNull(downloads.offline(selected)).readBytes())
                    assertTrue(it.player.playing && playing.same(it.player.episode))
                }
                assertEquals(3, calls.get())
                shot("ready")
                scenario.onActivity { app ->
                    click(app, "Назад")
                    click(app, "Загрузки")
                    val bin = nodes(app).first { it.contentDescription == "Удалить скачанное: " + selected.title }
                    assertTrue((bin.parent as View).performClick())
                    assertTrue(selected.same(app.preview))
                    assertEquals("Скачано", action(app).contentDescription)
                    app.goBack()
                    click(app, "Подписки")
                }
                // Explicit podcast entry as well as the feed and Downloads routes.
                scenario.onActivity { app ->
                    val subscriptionTitle = nodes(app).filterIsInstance<TextView>().firstOrNull {
                        it.text.toString() == show
                    } ?: error("Subscription row not found; visible text=" +
                        nodes(app).filterIsInstance<TextView>().map { it.text.toString() }.toList())
                    val subscriptionRow = generateSequence<View>(subscriptionTitle) { it.parent as? View }
                        .first { it.isClickable }
                    assertTrue(subscriptionRow.performClick())
                    assertEquals(source, app.channel)
                    val item = nodes(app).first { it.contentDescription == "Действия выпуска: " + selected.title }
                    assertTrue((item.parent as View).performClick())
                    assertEquals("Скачано", action(app).contentDescription)
                    // External deletion while preview stays open must refresh only its control.
                    downloads.delete(selected)
                }
                waitFor(scenario, "Deleted offline copy was not reflected in open page") {
                    action(it).contentDescription == "Скачать выпуск"
                }
                shot("deleted")
                scenario.onActivity { app ->
                    assertTrue(app.player.playing && playing.same(app.player.episode))
                    click(app, "Пауза")
                }
                waitFor(scenario, "Mini Pause did not work") { !it.player.playing }
                shot("mini-paused")
                scenario.onActivity { click(it, "Воспроизвести") }
                waitFor(scenario, "Mini Play did not work") { it.player.playing }
            }
        } finally {
            release.set(true)
            downloads.cancel(selected)
            downloads.delete(selected)
            downloads.delete(playing)
        }
    }
}
