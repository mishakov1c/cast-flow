// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype

import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith

/** One real UI → order → offline end-of-stream → status/filter pass on a disposable Android 35. */
@RunWith(AndroidJUnit4::class)
class DownloadedSequenceTest {
    private val instrument = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrument.targetContext
    private val feed = "https://example.invalid/download-order.xml"
    private val items = listOf("Series A", "Series B", "Series C").mapIndexed { i, name ->
        Podcast.Episode(feed, "Synthetic sequence", name, "https://example.invalid/order$i.wav", 4, 10L - i, "")
    }

    private fun waitFor(message: String, predicate: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 20_000L
        while (SystemClock.elapsedRealtime() < deadline) {
            if (predicate()) return
            SystemClock.sleep(60L)
        }
        fail(message)
    }

    private fun views(root: View): Sequence<View> = sequence {
        if (root.visibility != View.VISIBLE) return@sequence
        yield(root)
        if (root is ViewGroup) for (i in 0 until root.childCount) yieldAll(views(root.getChildAt(i)))
    }

    private fun wav(): ByteArray {
        val count = 4 * 8_000
        val data = ByteBuffer.allocate(44 + count * 2).order(ByteOrder.LITTLE_ENDIAN)
        data.put("RIFF".toByteArray()).putInt(36 + count * 2).put("WAVEfmt ".toByteArray())
        data.putInt(16).putShort(1).putShort(1).putInt(8000).putInt(16000).putShort(2).putShort(16)
        data.put("data".toByteArray()).putInt(count * 2)
        repeat(count) { data.putShort((it % 400).toShort()) }
        return data.array()
    }

    private fun clickMenuLabel(label: String): Boolean {
        val tree = instrument.uiAutomation.rootInActiveWindow ?: return false
        for (match in tree.findAccessibilityNodeInfosByText(label)) {
            if (match.text?.toString() != label) continue
            var node: AccessibilityNodeInfo? = match
            while (node != null) {
                if (node.isClickable && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
                node = node.parent
            }
        }
        return false
    }

    @Test fun followsPersistedDownloadOrderAndMarksOnlyFinishedItems() {
        assertTrue(context.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0)
        val downloads = EpisodeDownloads.get(context)
        val hitCount = AtomicInteger()
        val pcm = wav()
        val transfer = Transport(Transport.Connector { url ->
            check(items.any { it.audio == url.toString() })
            hitCount.incrementAndGet()
            object : HttpURLConnection(url) {
                override fun getResponseCode() = 200
                override fun getContentType() = "audio/wav"
                override fun getContentLengthLong() = pcm.size.toLong()
                override fun getInputStream() = ByteArrayInputStream(pcm)
                override fun connect() = Unit
                override fun disconnect() = Unit
                override fun usingProxy() = false
            }
        })
        val (a, b, c) = items
        Library(context).use { it.save(Podcast(feed, a.show, items), false) }
        try {
            assertTrue(context.getSharedPreferences("episodes", android.content.Context.MODE_PRIVATE)
                .edit().putBoolean("new-only", true).commit())
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                fun state(predicate: (MainActivity) -> Boolean): Boolean {
                    var result = false
                    scenario.onActivity { result = predicate(it) }
                    return result
                }

                waitFor("The app did not open the synthetic library") { state { it.ready } }
                scenario.onActivity { app ->
                    app.player.setSpeed(10)
                    items.forEach { app.requestDownload(it, transfer) }
                }
                waitFor("Three explicit downloads did not finish") { items.all { downloads.offline(it) != null } }
                assertEquals(3, hitCount.get())
                scenario.onActivity { app ->
                    app.downloaded()
                    val root = requireNotNull(app.findViewById<View>(android.R.id.content))
                    assertTrue(views(root).none { it.contentDescription?.startsWith("Порядок загрузки: ") == true })
                    assertTrue(views(root).first { it.contentDescription == "Изменить порядок загрузок" }.performClick())
                    assertTrue(views(root).none { it.contentDescription?.startsWith("Удалить скачанное: ") == true })
                    val reorder = views(root).first { it.contentDescription == "Порядок загрузки: " + b.title }
                    assertFalse(views(root).any { it.contentDescription?.startsWith("Воспроизвести: ") == true })
                    assertFalse((reorder.parent as View).isClickable)
                    assertTrue(reorder.performClick())
                }
                waitFor("Accessible download movement was not available") { clickMenuLabel("Выше") }
                waitFor("Reorder was not stored on disk") { DownloadOrder(context).ordered(items) == listOf(b, a, c) }

                scenario.recreate()
                waitFor("The recreated app did not read the order") { state { it.ready } }
                scenario.onActivity { app ->
                    app.downloaded()
                    val root = requireNotNull(app.findViewById<View>(android.R.id.content))
                    val display = views(root).filterIsInstance<TextView>()
                        .map { it.text.toString() }.filter { title -> items.any { it.title == title } }.toList()
                    assertEquals(listOf(b.title, a.title, c.title), display.take(3))
                    val selected = app.player.episode
                    val trash = views(root).first { it.contentDescription == "Удалить скачанное: " + b.title }
                    assertTrue((trash.parent as View).performClick())
                    assertTrue(b.same(app.preview) && app.player.episode === selected && !app.player.playing)
                    val play = views(root).first { it.contentDescription == "Воспроизвести: " + b.title }
                    assertTrue(play.performClick())
                    app.goBack()
                    assertTrue(app.offlineShelf && app.preview == null)
                }
                waitFor("The selected downloaded file did not play") {
                    state { b.same(it.player.episode) && it.player.playing && it.player.position > 250 }
                }
                waitFor("EOF did not mark B and open A in the saved order") {
                    state { a.same(it.player.episode) && it.player.playing && it.player.position > 180 && it.library.listenedTo(b) }
                }
                waitFor("EOF did not mark A and open C in the saved order") {
                    state { c.same(it.player.episode) && it.player.playing && it.player.position > 180 && it.library.listenedTo(a) }
                }
                scenario.onActivity { app ->
                    app.togglePlayback()
                    assertFalse(app.library.listenedTo(c))
                    app.section(true)
                    val root = requireNotNull(app.findViewById<View>(android.R.id.content))
                    assertFalse(views(root).any { it.contentDescription == "Все" || it.contentDescription == "Новые" })
                    val labels = views(root).filterIsInstance<TextView>().map { it.text.toString() }.toList()
                    assertTrue(c.title in labels)
                    assertTrue(a.title in labels && b.title in labels)
                    assertEquals(2, labels.count { it == "Прослушано" })
                    val palette = Design(app)
                    fun color(title: String) = views(root).filterIsInstance<TextView>().first { it.text == title }.currentTextColor
                    assertEquals(palette.muted, color(a.title))
                    assertEquals(palette.muted, color(b.title))
                    assertEquals(palette.text, color(c.title))
                    assertEquals(3, views(root).count { it.contentDescription == "Скачано" })
                }
                Library(context).use { store ->
                    val saved = store.load()
                    assertTrue(saved.listenedTo(a) && saved.listenedTo(b))
                    assertFalse(saved.listenedTo(c))
                }
                assertEquals("Neither the stored order nor following playback may kick the download queue", 3, hitCount.get())
            }
        } finally {
            val flushed = CountDownLatch(1)
            instrument.runOnMainSync {
                PlaybackRuntime.get(context).apply {
                    select(null, 0)
                    disk.execute {
                        for (item in items) order.forget(item)
                        flushed.countDown()
                    }
                }
            }
            assertTrue(flushed.await(8, TimeUnit.SECONDS))
            items.forEach(downloads::delete)
            Library(context).use { it.remove(feed) }
            assertTrue(context.getSharedPreferences("episodes", android.content.Context.MODE_PRIVATE)
                .edit().remove("new-only").commit())
        }
    }
}
