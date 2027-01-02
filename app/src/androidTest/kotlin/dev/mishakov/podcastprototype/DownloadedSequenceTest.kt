// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype

import android.os.SystemClock
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import androidx.lifecycle.Lifecycle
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
    @org.junit.Before fun allowNotificationsOnTestDevice() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        if (android.os.Build.VERSION.SDK_INT >= 33)
            instrumentation.uiAutomation.grantRuntimePermission(instrumentation.targetContext.packageName,
                android.Manifest.permission.POST_NOTIFICATIONS)
    }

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
            if (match.text?.toString() != label && match.contentDescription?.toString() != label) continue
            var node: AccessibilityNodeInfo? = match
            while (node != null) {
                if (node.isClickable && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
                node = node.parent
            }
        }
        return false
    }

    private fun shell(command: String): String =
        ParcelFileDescriptor.AutoCloseInputStream(instrument.uiAutomation.executeShellCommand(command)).use {
            it.bufferedReader().readText()
        }

    @Test fun oldestContinuesOfflineAcrossScreenOffSkippingListenedAndMissingThenStopsAtEnd() {
        assertEquals("1", shell("getprop ro.kernel.qemu").trim())
        val (newest, middle, oldest) = items
        val missing = Podcast.Episode(feed, newest.show, "Missing data",
            "https://example.invalid/order-missing.wav", 4, middle.published, "")
        val downloads = EpisodeDownloads.get(context)
        val pcm = wav()
        val hitCount = AtomicInteger()
        val allItems = items + missing
        val transfer = Transport(Transport.Connector { url ->
            check(allItems.any { it.audio == url.toString() })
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
        Library(context).use {
            it.save(Podcast(feed, newest.show, allItems), false)
            assertTrue(it.markListened(middle, true))
        }
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                fun state(predicate: (MainActivity) -> Boolean): Boolean {
                    var result = false
                    scenario.onActivity { result = predicate(it) }
                    return result
                }
                fun runtime(predicate: (PlaybackRuntime) -> Boolean): Boolean {
                    var result = false
                    instrument.runOnMainSync { result = predicate(PlaybackRuntime.get(context)) }
                    return result
                }
                waitFor("Fixture library did not open") { state { it.ready } }
                scenario.onActivity { app ->
                    app.player.setSpeed(10)
                    allItems.forEach { app.requestDownload(it, transfer) }
                }
                waitFor("Four local files were not downloaded") { allItems.all { downloads.offline(it) != null } }
                // Remove an episode after it was downloaded; it must never be streamed by the queue.
                downloads.delete(missing)
                waitFor("Removed file still available") { downloads.offline(missing) == null }
                assertEquals(4, hitCount.get())
                scenario.onActivity { app ->
                    assertEquals(DownloadOrder.Mode.OLDEST, app.audio.order.mode)
                    app.downloaded()
                    val root = app.window.decorView
                    val shown = views(root).filterIsInstance<TextView>()
                        .map { it.text.toString() }.filter { title -> items.any { it.title == title } }.toList()
                    assertEquals(listOf(oldest.title, middle.title, newest.title), shown.take(3))
                    val row = views(root).first { it.contentDescription == "Удалить скачанное: " + oldest.title }.parent as View
                    assertTrue(row.performClick())
                    assertTrue(views(root).first { it.contentDescription == "Воспроизвести: " + oldest.title }.performClick())
                    app.goBack()
                }
                waitFor("Oldest download did not start") {
                    state { oldest.same(it.player.episode) && it.player.playing && it.player.position > 120 }
                }
                scenario.onActivity { it.togglePlayback() } // Pause the same item, not the queue.
                SystemClock.sleep(4_300)
                assertTrue(state { oldest.same(it.player.episode) && !it.player.playing && !it.library.listenedTo(oldest) })
                scenario.recreate()
                waitFor("Downloads shelf or paused item was not restored") {
                    state { it.ready && it.offlineShelf && oldest.same(it.player.episode) && !it.player.playing }
                }
                scenario.onActivity { it.togglePlayback() } // Resume via the actual mini-player action.
                waitFor("Downloaded mini-player resume did not start") { state { it.player.playing } }
                scenario.moveToState(Lifecycle.State.CREATED)
                shell("input keyevent KEYCODE_SLEEP")
                val power = context.getSystemService(PowerManager::class.java)
                waitFor("Emulator screen did not turn off") { !power.isInteractive }
                waitFor("Background EOF did not skip listened and missing files to the next unlistened download") {
                    runtime {
                        assertFalse("Already listened item was selected in the queue", middle.same(it.player.episode))
                        assertFalse("Removed item was selected in the queue", missing.same(it.player.episode))
                        newest.same(it.player.episode) && it.player.playing && it.player.position > 120
                    }
                }
                assertFalse(power.isInteractive)
                waitFor("The final item did not finish and stop without wrapping") {
                    runtime { newest.same(it.player.episode) && !it.playingOrLoading && !it.pending }
                }
                waitFor("EOF markers were not persisted") {
                    Library(context).use {
                        val saved = it.load()
                        saved.listenedTo(oldest) && saved.listenedTo(middle) && saved.listenedTo(newest) &&
                            !saved.listenedTo(missing)
                    }
                }
                assertEquals("Offline transitions must not request new downloads", 4, hitCount.get())
            }
        } finally {
            shell("input keyevent KEYCODE_WAKEUP")
            shell("wm dismiss-keyguard")
            val flushed = CountDownLatch(1)
            instrument.runOnMainSync {
                PlaybackRuntime.get(context).apply {
                    select(null, 0)
                    disk.execute {
                        allItems.forEach { order.forget(it) }
                        order.changeMode(DownloadOrder.Mode.OLDEST)
                        flushed.countDown()
                    }
                }
            }
            assertTrue(flushed.await(8, TimeUnit.SECONDS))
            allItems.forEach(downloads::delete)
            Library(context).use { it.remove(feed) }
        }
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
                    assertTrue(views(root).first { it.contentDescription == "Сортировка загрузок. Сначала старые" }.performClick())
                }
                waitFor("Manual sort mode was not available") { clickMenuLabel("Вручную") }
                waitFor("Manual sort mode was not persisted") { DownloadOrder(context).mode == DownloadOrder.Mode.MANUAL }
                waitFor("Manual reorder UI did not appear") {
                    state { app -> views(app.window.decorView).any { it.contentDescription == "Изменить порядок загрузок" } }
                }
                scenario.onActivity { app ->
                    val root = requireNotNull(app.findViewById<View>(android.R.id.content))
                    assertTrue(views(root).first { it.contentDescription == "Изменить порядок загрузок" }.performClick())
                    assertTrue(views(root).none { it.contentDescription?.startsWith("Удалить скачанное: ") == true })
                    val reorder = views(root).first { it.contentDescription == "Порядок загрузки: " + b.title }
                    assertFalse(views(root).any { it.contentDescription?.startsWith("Воспроизвести: ") == true })
                    assertFalse((reorder.parent as View).isClickable)
                    assertTrue(reorder.performClick())
                }
                waitFor("Accessible download movement was not available") { clickMenuLabel("Выше") }
                waitFor("Reorder was not stored on disk") { DownloadOrder(context).ordered(items) == listOf(b, a, c) }

                // Storage commit precedes MainActivity's UI-thread saving=false and redraw.
                // Await the actual moved row order, not just the persisted preference.
                waitFor("Manual reorder UI did not reflect the durable order") {
                    state { app ->
                        val rows = views(app.window.decorView).filterIsInstance<TextView>()
                            .map { it.text.toString() }.filter { title -> items.any { it.title == title } }.toList()
                        rows.take(3) == listOf(b.title, a.title, c.title)
                    }
                }

                // Switching date modes must leave saved manual ranks intact.
                fun changeSort(previous: String, next: DownloadOrder.Mode) {
                    waitFor("Downloads window did not regain focus before choosing " + next.label) {
                        state { it.hasWindowFocus() }
                    }
                    instrument.waitForIdleSync()
                    scenario.onActivity { app ->
                        val root = requireNotNull(app.findViewById<View>(android.R.id.content))
                        assertTrue(views(root).first { it.contentDescription == "Сортировка загрузок. " + previous }.performClick())
                    }
                    waitFor("Sort menu did not offer " + next.label) { clickMenuLabel(next.label) }
                    waitFor("Sort mode was not stored") { DownloadOrder(context).mode == next }
                    waitFor("Sort mode was not reflected in the UI") {
                        state { app -> views(app.window.decorView).any { it.contentDescription == "Сортировка загрузок. " + next.label } }
                    }
                    scenario.onActivity { app ->
                        val displayed = views(app.window.decorView).filterIsInstance<TextView>()
                            .map { it.text.toString() }.filter { title -> items.any { it.title == title } }.toList()
                        val expected = when (next) {
                            DownloadOrder.Mode.NEWEST -> listOf(a, b, c)
                            DownloadOrder.Mode.OLDEST -> listOf(c, b, a)
                            DownloadOrder.Mode.MANUAL -> listOf(b, a, c)
                        }
                        assertEquals(expected.map { it.title }, displayed.take(3))
                    }
                }
                changeSort("Вручную", DownloadOrder.Mode.NEWEST)
                changeSort("Сначала новые", DownloadOrder.Mode.OLDEST)
                changeSort("Сначала старые", DownloadOrder.Mode.MANUAL)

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
                    assertFalse("Listened state must no longer create a visible text row", "Прослушано" in labels)
                    val palette = Design(app)
                    fun title(ep: Podcast.Episode) = views(root).filterIsInstance<TextView>().first { it.text == ep.title }
                    for (ep in listOf(a, b)) {
                        val label = title(ep)
                        assertEquals("Прослушано", label.stateDescription)
                        assertTrue(views(label.parent as View).filterIsInstance<TextView>()
                            .filter { it.text.isNotEmpty() }.all { it.currentTextColor == palette.listenedInk })
                    }
                    assertEquals(palette.text, title(c).currentTextColor)
                    assertEquals(3, views(root).count { it.contentDescription == "Скачано" })
                    assertTrue(views(root).first { it.contentDescription == "Действия выпуска: " + a.title }.performClick())
                }
                Library(context).use { store ->
                    val saved = store.load()
                    assertTrue(saved.listenedTo(a) && saved.listenedTo(b))
                    assertFalse(saved.listenedTo(c))
                }
                waitFor("Mark as unlistened action was unavailable") { clickMenuLabel("Отметить непрослушанным") }
                waitFor("Mark as unlistened did not refresh the feed") {
                    state { app ->
                        !app.library.listenedTo(a) && views(app.window.decorView).filterIsInstance<TextView>()
                            .any { it.text == a.title && it.currentTextColor == Design(app).text }
                    }
                }
                scenario.onActivity { app ->
                    // Other views of the same record must follow the restored state immediately.
                    fun checkText() {
                        val root = app.window.decorView
                        val palette = Design(app)
                        val aTitle = views(root).filterIsInstance<TextView>().first { it.text == a.title }
                        val bTitle = views(root).filterIsInstance<TextView>().first { it.text == b.title }
                        assertEquals(palette.text, aTitle.currentTextColor)
                        assertEquals(palette.listenedInk, bTitle.currentTextColor)
                        assertTrue(views(bTitle.parent as View).filterIsInstance<TextView>()
                            .filter { it.text.isNotEmpty() }.all { it.currentTextColor == palette.listenedInk })
                        assertFalse(views(root).filterIsInstance<TextView>().any { it.text == "Прослушано" })
                    }
                    app.downloaded()
                    checkText()
                    app.section(false)
                    app.details(app.library.shows.getValue(feed))
                    checkText()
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
                        order.changeMode(DownloadOrder.Mode.OLDEST)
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
