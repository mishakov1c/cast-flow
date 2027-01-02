// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Rect
import android.widget.ScrollView
import android.widget.EditText
import android.view.MotionEvent
import android.view.inputmethod.EditorInfo
import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.nio.ByteBuffer
import java.nio.ByteOrder
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class CompactUiDeviceScreenshots {
    private val probe = InstrumentationRegistry.getInstrumentation()
    private val context get() = probe.targetContext
    private fun views(view: View): Sequence<View> = sequence {
        if (view.visibility != View.VISIBLE) return@sequence
        yield(view)
        if (view is ViewGroup) for (i in 0 until view.childCount) yieldAll(views(view.getChildAt(i)))
    }

    private fun click(app: Activity, label: String) {
        val node = views(app.window.decorView).first { it.contentDescription == label }
        assertTrue(node.performClick())
    }

    private fun shot(prefix: String, name: String) {
        probe.waitForIdleSync()
        SystemClock.sleep(160)
        val image = requireNotNull(probe.uiAutomation.takeScreenshot())
        try {
            val directory = requireNotNull(context.getExternalFilesDir("castflow-compact-screens"))
            File(directory, "$prefix-$name.png").outputStream().use {
                assertTrue(image.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally { image.recycle() }
    }

    @Test fun captureProductionViews() {
        val prefix = InstrumentationRegistry.getArguments().getString("compactVariant") ?: return
        require(prefix in setOf("narrow-dark-320dp", "wide-light-430dp"))
        ParcelFileDescriptor.AutoCloseInputStream(probe.uiAutomation.executeShellCommand("getprop ro.kernel.qemu")).use {
            assertEquals("1", it.bufferedReader().readText().trim())
        }
        val sources = List(3) { "https://example.invalid/compact-$it.xml" }
        Library(context).use { db ->
            assertTrue("Screenshot lab must start without a user library", db.load().shows.isEmpty())
            sources.forEachIndexed { i, source ->
                val title = if (i == 1) "Январь" else "Подкаст $i — длинное название из нескольких слов"
                // Keep a full row below the fold even at 430 x 900 dp with compact metadata.
                db.save(Podcast(source, title, List(8) { n ->
                    Podcast.Episode(source, title, "Выпуск $n — проверяем длинные названия на экране",
                        "https://example.invalid/compact-$i-$n.mp3", 2543, 1_768_000_000_000L + 86400000L * n,
                        "Идём вдоль набережной, слушаем ночной город и узнаём, как записывают звуки улиц.")
                }, "", "Описание подкаста для проверки компактной шапки."), false)
            }
        }
        val downloads = EpisodeDownloads.get(context)
        val seeded = Library(context).use { it.load().shows.getValue(sources.last()).episodes.take(3) }
        Library(context).use { db ->
            assertTrue(db.markListened(seeded[1], true))
            val latest = db.load().shows.getValue(sources.first()).episodes.maxBy { it.published }
            assertTrue(db.markListened(latest, true))
            val latestPodcast = db.load().shows.getValue(sources.last()).episodes.maxBy { it.published }
            assertTrue(db.markListened(latestPodcast, true))
        }
        val wav = ByteBuffer.allocate(44 + 8000 * 90 * 2).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()); putInt(capacity() - 8); put("WAVEfmt ".toByteArray())
            putInt(16); putShort(1); putShort(1); putInt(8000); putInt(16000); putShort(2); putShort(16)
            put("data".toByteArray()); putInt(capacity() - 44)
        }.array()
        val transport = Transport(Transport.Connector { url ->
            check(seeded.any { it.audio == url.toString() })
            object : HttpURLConnection(url) {
                override fun getResponseCode() = 200
                override fun getContentType() = "audio/wav"
                override fun getContentLengthLong() = wav.size.toLong()
                override fun getInputStream() = ByteArrayInputStream(wav)
                override fun connect() = Unit
                override fun disconnect() = Unit
                override fun usingProxy() = false
            }
        })
        seeded.take(2).forEach { episode ->
            assertTrue(downloads.enqueue(episode, transport))
            downloads.run(requireNotNull(downloads.next())) {}
            assertEquals(TransferMode.READY, downloads.view(episode).mode)
        }
        assertTrue(downloads.enqueue(seeded.last(), transport))
        assertEquals(TransferMode.QUEUED, downloads.view(seeded.last()).mode)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val deadline = SystemClock.elapsedRealtime() + 15_000
                var ready = false
                while (!ready && SystemClock.elapsedRealtime() < deadline) {
                    scenario.onActivity { ready = it.ready }
                    if (!ready) SystemClock.sleep(50)
                }
                assertTrue(ready)
                shot(prefix, "subscriptions")
                scenario.onActivity { click(it, "Сетка") }
                shot(prefix, "grid")
                scenario.onActivity { app ->
                    val covers = views(app.window.decorView).filterIsInstance<Design.Artwork>().toList()
                    assertEquals(3, covers.size)
                    val firstRow = covers.take(if (prefix.startsWith("narrow")) 2 else 3)
                    assertEquals(1, firstRow.map { IntArray(2).also(it::getLocationOnScreen)[1] }.distinct().size)
                    click(app, app.library.shows.getValue(sources.last()).title)
                }
                fun verifySearch(name: String) {
                    scenario.onActivity { app ->
                        val nodes = views(app.window.decorView)
                        assertTrue(nodes.none { it is EditText })
                        assertTrue(nodes.none { it.contentDescription?.startsWith("Воспроизвести: ") == true })
                        click(app, "Поиск по выпускам")
                    }
                    probe.waitForIdleSync()
                    SystemClock.sleep(400)
                    scenario.onActivity { app ->
                        val nodes = views(app.window.decorView)
                        val input = nodes.filterIsInstance<EditText>().single()
                        assertTrue(input.hasFocus())
                        input.setText("Выпуск 7")
                        input.onEditorAction(EditorInfo.IME_ACTION_SEARCH)
                        assertEquals(if (app.timeline) 3 else 1,
                            nodes.count { it.contentDescription?.startsWith("Действия выпуска: ") == true })
                    }
                    shot(prefix, name)
                    scenario.onActivity { app ->
                        click(app, "Очистить поиск")
                        assertTrue(views(app.window.decorView).filterIsInstance<EditText>().single().text.isEmpty())
                        app.goBack()
                    }
                    probe.waitForIdleSync()
                    SystemClock.sleep(400)
                    scenario.onActivity { app ->
                        assertTrue(views(app.window.decorView).none { it is EditText })
                        assertTrue(app.timeline || app.channel != null)
                    }
                }
                fun verifyListenedRows(app: MainActivity) {
                    val palette = Design(app)
                    val labels = views(app.window.decorView).filterIsInstance<TextView>().toList()
                    val listened = labels.filter { it.stateDescription == "Прослушано" }
                    assertTrue("Listened fixture must be visible as a real row", listened.isNotEmpty())
                    assertFalse(labels.any { it.text == "Прослушано" })
                    val foreground = android.graphics.Color.luminance(palette.listenedInk)
                    val background = android.graphics.Color.luminance(palette.bg)
                    val contrast = (maxOf(foreground, background) + 0.05f) / (minOf(foreground, background) + 0.05f)
                    assertTrue("Listened text must retain 4.5:1 contrast", contrast >= 4.5f)
                    for (title in listened) {
                        assertTrue(views(title.parent as View).filterIsInstance<TextView>()
                            .filter { it.text.isNotEmpty() }.all { it.currentTextColor == palette.listenedInk })
                    }
                }
                scenario.onActivity { verifyListenedRows(it) }
                shot(prefix, "podcast")
                verifySearch("podcast-search")
                scenario.onActivity { app ->
                    val scroll = views(app.window.decorView).filterIsInstance<ScrollView>().first()
                    scroll.scrollTo(0, scroll.getChildAt(0).height)
                    assertTrue("Podcast scrollY=${scroll.scrollY}, content=${scroll.getChildAt(0).height}, viewport=${scroll.height}",
                        scroll.scrollY >= Design(app).dp(48))
                }
                shot(prefix, "podcast-collapsed")
                scenario.onActivity { app ->
                    app.goBack()
                    assertTrue(app.channel == null)
                    click(app, "Лента")
                }
                scenario.onActivity { verifyListenedRows(it) }
                shot(prefix, "feed")
                verifySearch("feed-search")
                scenario.onActivity { click(it, "Загрузки") }
                probe.waitForIdleSync()
                scenario.onActivity { app ->
                    verifyListenedRows(app)
                    val sorter = views(app.window.decorView).first {
                        it.contentDescription == "Сортировка загрузок. Сначала старые"
                    }
                    val bounds = Rect()
                    assertTrue(sorter.getGlobalVisibleRect(bounds) && bounds.width() == sorter.width &&
                        bounds.height() == sorter.height && bounds.height() >= 48)
                    assertTrue(sorter.performClick())
                }
                shot(prefix, "downloads-sort")
                // Dismiss using the actual negative button in the sort dialog. The global
                // Back action can be consumed by a newly initialized IME on clean AVDs.
                val cancelDeadline = SystemClock.uptimeMillis() + 5_000
                var canceledSort = false
                while (!canceledSort && SystemClock.uptimeMillis() < cancelDeadline) {
                    val root = probe.uiAutomation.rootInActiveWindow
                    val button = root?.findAccessibilityNodeInfosByText("Отмена")?.firstOrNull {
                        it.className?.toString() == "android.widget.Button" &&
                            it.text?.toString()?.equals("Отмена", ignoreCase = true) == true
                    }
                    if (button != null) canceledSort = button.performAction(
                        android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK)
                    if (!canceledSort) SystemClock.sleep(50)
                }
                assertTrue("Sort dialog's actual Cancel button was not clickable", canceledSort)
                probe.waitForIdleSync()
                // The dismiss animation can still intercept a real tap after the dialog is gone
                // from the activity tree. Wait for the window to regain focus and finish animating.
                val dismissDeadline = SystemClock.uptimeMillis() + 5_000
                var hasWindowFocus = false
                while (!hasWindowFocus && SystemClock.uptimeMillis() < dismissDeadline) {
                    scenario.onActivity { hasWindowFocus = it.hasWindowFocus() }
                    if (!hasWindowFocus) SystemClock.sleep(50)
                }
                assertTrue("Downloads window did not regain focus after closing sort menu; active=" +
                    probe.uiAutomation.rootInActiveWindow?.let { "${it.packageName}/${it.className}" }, hasWindowFocus)
                SystemClock.sleep(400)
                probe.waitForIdleSync()
                val coverBounds = Rect()
                scenario.onActivity { app ->
                    assertEquals(DownloadOrder.Mode.OLDEST, app.audio.order.mode)
                    val titles = views(app.window.decorView).filterIsInstance<TextView>().map { it.text.toString() }.toList()
                    assertTrue(titles.contains("Скачанные выпуски · 2") && titles.contains("В очереди"))
                    val nodes = views(app.window.decorView)
                    assertEquals(2, nodes.count { it.contentDescription?.startsWith("Удалить скачанное: ") == true })
                    assertTrue(nodes.none { it.contentDescription?.startsWith("Действия выпуска: ") == true })
                    assertTrue(nodes.none { it.contentDescription?.startsWith("Воспроизвести: ") == true })
                    val bin = nodes.first { it.contentDescription == "Удалить скачанное: " + seeded.first().title }
                    val row = bin.parent as ViewGroup
                    assertTrue(row.isClickable && !row.isLongClickable)
                    val play = views(row).single { it.contentDescription == "Воспроизвести выпуск: " + seeded.first().title }
                    assertEquals(listOf(play, bin), views(row).filter { it !== row && it.isClickable }.toList())
                    val cover = views(row).filterIsInstance<Design.Artwork>().single()
                    assertTrue(cover.parent === play && cover.getGlobalVisibleRect(coverBounds))
                    assertTrue(play.width >= Design(app).dp(48) && play.height >= Design(app).dp(48))
                }
                val down = SystemClock.uptimeMillis()
                for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                    val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action,
                        coverBounds.exactCenterX(), coverBounds.exactCenterY(), 0)
                    try { probe.sendPointerSync(event) } finally { event.recycle() }
                }
                probe.waitForIdleSync()
                fun await(label: String, condition: (MainActivity) -> Boolean) {
                    val until = SystemClock.elapsedRealtime() + 15_000
                    while (SystemClock.elapsedRealtime() < until) {
                        var pass = false
                        scenario.onActivity { pass = condition(it) }
                        if (pass) return
                        SystemClock.sleep(70)
                    }
                    throw AssertionError(label)
                }
                await("Artwork tap must start offline audio, not open the episode") {
                    seeded.first().same(it.player.episode) && it.player.playing && it.preview == null
                }
                scenario.onActivity { app ->
                    click(app, "Пауза выпуска: " + seeded.first().title)
                }
                await("Artwork Pause did not work") { !it.player.playing && it.preview == null }
                scenario.onActivity { app ->
                    val bin = views(app.window.decorView).first { it.contentDescription == "Удалить скачанное: " + seeded.first().title }
                    assertTrue((bin.parent as View).performClick())
                    assertTrue("Row click must still open details without playback",
                        seeded.first().same(app.preview) && !app.player.playing)
                    app.goBack()
                    assertTrue(app.offlineShelf && app.preview == null)
                    click(app, "Воспроизвести выпуск: " + seeded.first().title)
                }
                await("Artwork Play did not resume offline audio") { seeded.first().same(it.player.episode) && it.player.playing && it.preview == null }
                shot(prefix, "downloads")
                shot(prefix, "mini-playing")
                scenario.onActivity { app ->
                    click(app, "Вперёд на 30 секунд")
                    assertTrue(!app.expanded)
                }
                await("Mini player did not seek +30 sec") { it.player.position in 28_000..37_000 && !it.expanded }
                scenario.onActivity { app ->
                    click(app, "Назад на 15 секунд")
                    assertTrue(!app.expanded)
                }
                await("Mini player did not seek -15 sec") { it.player.position in 13_000..23_000 && !it.expanded }
                scenario.onActivity { click(it, "Лента") }
                probe.waitForIdleSync()
                scenario.onActivity { app ->
                    val target = "Действия выпуска: " + seeded.first().title
                    val menu = views(app.window.decorView).first { candidate ->
                        candidate.contentDescription == target && views(candidate.parent as View)
                            .any { it.contentDescription == "Скачано" }
                    }
                    assertTrue(menu.performClick())
                }
                shot(prefix, "episode-menu")
                probe.uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)
                probe.waitForIdleSync()
                fun feedScroll(app: MainActivity) = views(app.window.decorView).filterIsInstance<ScrollView>().first()
                scenario.onActivity { app ->
                    val feed = feedScroll(app)
                    feed.scrollTo(0, 120)
                    assertEquals(120, feed.scrollY)
                    val entry = views(feed).first { it.contentDescription?.startsWith("Действия выпуска: ") == true }
                    assertTrue((entry.parent as View).performClick())
                    val page = requireNotNull(app.preview)
                    assertTrue(!page.same(app.player.episode) && seeded.first().same(app.player.episode) && app.player.playing)
                    assertTrue(views(app.window.decorView).filterIsInstance<TextView>().any { it.text.toString() == page.description })
                }
                shot(prefix, "episode-details")
                scenario.recreate()
                await("Episode preview or current playback lost on recreation") {
                    it.ready && it.preview != null && !it.expanded && seeded.first().same(it.player.episode) && it.player.playing
                }
                scenario.onActivity { click(it, "Назад") }
                await("Feed position lost after leaving episode details") {
                    it.timeline && it.preview == null && feedScroll(it).scrollY == 120
                }
                scenario.onActivity { click(it, "Открыть плеер: " + seeded.first().title) }
                shot(prefix, "full-player")
                scenario.onActivity { app ->
                    assertTrue(app.expanded)
                    val all = views(app.window.decorView).toList()
                    val art = all.filterIsInstance<Design.Artwork>().single()
                    assertTrue(art.width >= 84 && art.width == art.height)
                    for (name in listOf("Скорость воспроизведения:", "Описание выпуска", "Загрузка выпуска. Скачано")) {
                        val action = all.first { it.contentDescription?.startsWith(name) == true }
                        val bounds = Rect()
                        assertTrue("$name clipped", action.getGlobalVisibleRect(bounds) && bounds.height() == action.height &&
                            bounds.width() == action.width && action.height >= 48)
                    }
                    click(app, "Описание выпуска")
                }
                shot(prefix, "player-description")
                probe.uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)
                probe.waitForIdleSync()
                scenario.onActivity { app ->
                    assertTrue(app.expanded)
                    val speed = views(app.window.decorView).first { it.contentDescription?.startsWith("Скорость воспроизведения:") == true }
                    assertTrue(speed.performClick())
                }
                shot(prefix, "player-speed")
                scenario.recreate()
                await("Expanded player did not survive recreation") { it.ready && it.expanded && it.player.playing }
                scenario.onActivity { click(it, "Назад") }
                await("Feed position lost after closing the restored player") {
                    it.timeline && !it.expanded && feedScroll(it).scrollY == 120
                }
                scenario.onActivity { click(it, "Загрузки") }
                scenario.recreate()
                await("Playback or download tab not restored") { it.ready && it.offlineShelf && seeded.first().same(it.player.episode) }
                scenario.onActivity { app ->
                    click(app, "Подписки")
                    assertTrue(!app.expanded && !app.offlineShelf && seeded.first().same(app.player.episode))
                    click(app, "Настройки")
                }
                shot(prefix, "settings")
                scenario.onActivity { it.goBack(); click(it, "Подписки"); click(it, "Добавить подкаст") }
                scenario.onActivity { assertTrue(it.adding) }
                shot(prefix, "rss-sheet")
                scenario.onActivity { it.goBack() }
            }
        } finally {
            Library(context).use { db -> sources.forEach(db::remove) }
        }
    }
}
