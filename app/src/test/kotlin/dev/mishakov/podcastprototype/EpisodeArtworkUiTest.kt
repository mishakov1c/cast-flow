// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import android.widget.ScrollView
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowAlertDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w392dp-h864dp-night-mdpi")
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class EpisodeArtworkUiTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val epArt = "https://images.example.org/episode.png"
    private val showArt = "https://images.example.org/show.png"
    private val title = "Как устроен город"
    private val description = "Заметки об архитектуре и звуках города."

    class ArtworkActivity : MainActivity() {
        override fun createTransport() = fixture
        companion object { lateinit var fixture: Transport }
    }

    private fun descendants(view: View): Sequence<View> = sequence {
        if (view.visibility != View.VISIBLE) return@sequence
        yield(view)
        if (view is ViewGroup) for (i in 0 until view.childCount) yieldAll(descendants(view.getChildAt(i)))
    }

    private fun await(message: String, condition: () -> Boolean) {
        repeat(500) {
            shadowOf(Looper.getMainLooper()).idleFor(15, TimeUnit.MILLISECONDS)
            if (condition()) return
            Thread.sleep(6)
        }
        fail(message)
    }

    private fun png(w: Int, h: Int, color: Int): ByteArray {
        val image = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        image.eraseColor(color)
        return try {
            ByteArrayOutputStream().also { assertTrue(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }.toByteArray()
        } finally { image.recycle() }
    }

    private fun fixture(hits: MutableList<String>, episode: ByteArray) {
        val fallback = png(64, 64, Color.BLUE)
        ArtworkActivity.fixture = Transport { url ->
            val uri = url.toString()
            hits.add(uri)
            Samples.Connection(url, "").apply {
                mime = "image/png"
                response = when (uri) {
                    epArt -> episode
                    showArt -> fallback
                    else -> throw AssertionError("The artwork path unexpectedly requested audio or RSS")
                }
            }
        }
    }

    private fun seed() {
        val selected = Podcast.Episode(Samples.FEED, "Город в наушниках", title, Samples.TRACK,
            1234, 4, description, epArt)
        Library(app).use {
            it.save(Podcast(Samples.FEED, selected.show, listOf(selected), showArt), false)
            it.position(selected, 12_300)
        }
    }

    private fun pixel(root: View): Int? = descendants(root).filterIsInstance<Design.Artwork>()
        .firstNotNullOfOrNull { it.thumbnail?.getPixel(0, 0) }

    private fun layout(root: View) {
        val metrics = root.resources.displayMetrics
        val width = root.width.takeIf { it > 0 } ?: metrics.widthPixels
        val height = root.height.takeIf { it > 0 } ?: metrics.heightPixels
        root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
        root.layout(0, 0, width, height)
        shadowOf(Looper.getMainLooper()).idleFor(35, TimeUnit.MILLISECONDS)
    }

    private fun row(root: View, label: String): View {
        val title = descendants(root).filterIsInstance<TextView>().first { it.text.toString() == label }
        return generateSequence<View>(title) { it.parent as? View }.first { it.isClickable }
    }

    private fun snapshot(root: View, name: String) {
        val path = System.getProperty("podcast.test.snapshots") ?: return
        val image = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
        try {
            root.draw(Canvas(image))
            File(path, name).outputStream().use { assertTrue(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally {
            image.recycle()
        }
    }

    @Test fun menuAndPlayerOpenTheSameAndroidChooserWithoutStartingPlayback() {
        fixture(CopyOnWriteArrayList(), png(128, 128, Color.RED))
        seed()
        Robolectric.buildActivity(ArtworkActivity::class.java).setup().use { session ->
            val ui = session.get()
            await("Library not ready") { ui.ready }
            val root = ui.requireViewById<View>(android.R.id.content)
            layout(root)
            fun sharedText(): String? {
                val chooser = requireNotNull(shadowOf(ui).nextStartedActivity)
                assertEquals(android.content.Intent.ACTION_CHOOSER, chooser.action)
                val send = requireNotNull(chooser.getParcelableExtra(
                    android.content.Intent.EXTRA_INTENT, android.content.Intent::class.java))
                assertEquals(android.content.Intent.ACTION_SEND, send.action)
                return send.getStringExtra(android.content.Intent.EXTRA_TEXT)
            }
            assertTrue(row(root, "Город в наушниках").performClick())
            layout(root)
            assertTrue(descendants(root).first { it.contentDescription == "Действия выпуска: $title" }.performClick())
            val menu = requireNotNull(org.robolectric.shadows.ShadowDialog.getLatestDialog())
            val items = descendants(requireNotNull(menu.window).decorView)
            assertTrue(items.none { it.contentDescription == "Описание выпуска" })
            assertTrue(items.single { it.contentDescription == "Скачать" }.isClickable)
            assertTrue(items.single { it.contentDescription == "Поделиться выпуском" }.performClick())
            val message = requireNotNull(sharedText())
            assertTrue(message.contains(title))
            val selected = ui.player.episode
            val position = ui.player.position
            assertTrue(row(root, title).performClick())
            layout(root)
            assertTrue(ui.preview?.same(selected) == true)
            assertTrue(descendants(root).filterIsInstance<TextView>().any { it.text.toString() == description })
            assertTrue(descendants(root).first { it.contentDescription == "Поделиться выпуском" }.performClick())
            assertEquals(message, sharedText())
            assertTrue(ui.player.episode === selected && ui.player.position == position && !ui.player.playing && !ui.player.loading)
            ui.goBack()
            layout(root)
            assertTrue(ui.channel == Samples.FEED && ui.preview == null)
            assertTrue(descendants(root).first { it.contentDescription == "Открыть плеер: $title" }.performClick())
            assertTrue(descendants(root).first { it.contentDescription == "Описание выпуска" }.performClick())
            val details = ShadowAlertDialog.getLatestAlertDialog()
            assertTrue(descendants(requireNotNull(details.window).decorView).filterIsInstance<TextView>()
                .any { it.text.toString() == description })
            details.dismiss()
            assertTrue(!ui.player.playing && !ui.player.loading)
            assertTrue(descendants(root).first { it.contentDescription == "Поделиться выпуском" }.performClick())
            assertEquals(message, sharedText())
            assertTrue(!ui.player.playing)
        }
    }

    @Test fun playerAndDescriptionPreferEpisodeAndCacheItForOfflineReopen() {
        val hits = CopyOnWriteArrayList<String>()
        fixture(hits, png(128, 128, Color.RED))
        seed()
        Robolectric.buildActivity(ArtworkActivity::class.java).setup().use { session ->
            val ui = session.get()
            await("Library not ready") { ui.ready }
            val root = ui.requireViewById<View>(android.R.id.content)
            layout(root)
            await("The visible subscription should show its artwork") { pixel(row(root, "Город в наушниках")) == Color.BLUE }
            assertEquals(listOf(showArt), hits.toList())
            ui.fullPlayer()
            await("Expanded player did not show episode art") { pixel(root) == Color.RED }
            assertEquals(listOf(showArt, epArt), hits.toList())
            val heading = descendants(root).first { it.contentDescription == "Описание выпуска" }
            assertTrue(heading.performClick())
            val dialog = ShadowAlertDialog.getLatestAlertDialog()
            val view = requireNotNull(dialog.window).decorView
            await("Real description dialog did not show the same episode art") { pixel(view) == Color.RED }
            assertTrue(descendants(view).filterIsInstance<TextView>().any { it.text.toString() == description })
            assertEquals(listOf(showArt, epArt), hits.toList())
            dialog.dismiss()
        }
        assertEquals(2, File(app.cacheDir, "podcast-art-v1").listFiles().orEmpty().size)
        Robolectric.buildActivity(ArtworkActivity::class.java).setup().use { reopened ->
            val ui = reopened.get()
            await("Library not ready on reopening") { ui.ready }
            ui.downloaded()
            ui.fullPlayer()
            val root = ui.requireViewById<View>(android.R.id.content)
            await("Offline shelf did not read the saved thumbnail") { pixel(root) == Color.RED }
        }
        assertEquals(listOf(showArt, epArt), hits.toList())
    }

    @Test fun invalidEpisodeImageFallsBackToShowWithoutRefetchOnDescription() {
        val hits = CopyOnWriteArrayList<String>()
        fixture(hits, "not an image".toByteArray())
        seed()
        Robolectric.buildActivity(ArtworkActivity::class.java).setup().use { session ->
            val ui = session.get()
            await("Library not ready") { ui.ready }
            val root = ui.requireViewById<View>(android.R.id.content)
            layout(root)
            await("The visible subscription should cache the fallback") { pixel(row(root, "Город в наушниках")) == Color.BLUE }
            ui.fullPlayer()
            await("Expanded player did not attempt the preferred item") { hits.contains(epArt) && pixel(root) == Color.BLUE }
            assertEquals(listOf(showArt, epArt), hits.toList())
            val snaps = System.getProperty("podcast.test.snapshots")
            if (snaps != null) {
                val image = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
                try {
                    root.draw(Canvas(image))
                    File(snaps, "09-episode-artwork-synthetic.png").outputStream().use {
                        assertTrue(image.compress(Bitmap.CompressFormat.PNG, 100, it))
                    }
                } finally { image.recycle() }
            }
            ui.describe(requireNotNull(ui.player.episode))
            val dialog = ShadowAlertDialog.getLatestAlertDialog()
            val view = requireNotNull(dialog.window).decorView
            await("Description did not share the fallback cover") { pixel(view) == Color.BLUE }
            assertEquals(listOf(showArt, epArt), hits.toList())
            dialog.dismiss()
        }
    }

    @Test fun visibleRowsUseSubscriptionAndEpisodeArtWithoutEagerOffscreenReads() {
        val farArt = "https://images.example.org/late-row.png"
        val series = "Синтетическая студия"
        val first = "Выпуск со своей обложкой"
        val fallback = "Выпуск с обложкой подкаста"
        val far = "Выпуск в конце страницы"
        val red = png(96, 96, Color.RED)
        val blue = png(96, 96, Color.BLUE)
        val green = png(96, 96, Color.GREEN)
        val hits = CopyOnWriteArrayList<String>()
        ArtworkActivity.fixture = Transport { url ->
            val address = url.toString()
            hits.add(address)
            Samples.Connection(url, "").apply {
                mime = "image/png"
                response = when (address) {
                    epArt -> red
                    showArt -> blue
                    farArt -> green
                    else -> throw AssertionError("List artwork requested unapproved fixture data")
                }
            }
        }
        val items = (0 until 25).map { i ->
            Podcast.Episode(Samples.FEED, series,
                when (i) { 0 -> first; 1 -> fallback; 24 -> far; else -> "Тестовый выпуск " + i },
                "https://audio.example.org/page-" + i + ".mp3", 110,
                1_700_000_000_000L - i * 60_000L, "",
                when (i) { 0 -> epArt; 24 -> farArt; else -> "" })
        }
        Library(app).use { it.save(Podcast(Samples.FEED, series, items, showArt), false) }
        Robolectric.buildActivity(ArtworkActivity::class.java).setup().use { session ->
            val ui = session.get()
            await("Library not ready") { ui.ready }
            val root = ui.requireViewById<View>(android.R.id.content)
            layout(root)
            await("Subscriptions did not resolve the actual cover") { pixel(row(root, series)) == Color.BLUE }
            assertEquals(listOf(showArt), hits.toList())
            snapshot(root, "10-subscriptions-real-artwork-synthetic.png")

            val nav = descendants(root).first { it.contentDescription == "Лента" }
            assertTrue(nav.performClick())
            layout(root)
            await("Timeline rows did not show the item and fallback art") {
                pixel(row(root, first)) == Color.RED && pixel(row(root, fallback)) == Color.BLUE
            }
            assertNull(pixel(row(root, far)))
            assertEquals(listOf(showArt, epArt), hits.toList())
            snapshot(root, "11-timeline-row-artwork-synthetic.png")
            val scroll = descendants(root).filterIsInstance<ScrollView>().first()
            assertTrue(scroll.getChildAt(0).height > scroll.height * 2)
            scroll.scrollTo(0, scroll.getChildAt(0).height - scroll.height)
            await("An item did not load when it entered the viewport") { pixel(row(root, far)) == Color.GREEN }
            assertNull("A view scrolled away should release its bitmap", pixel(row(root, first)))
            assertEquals(listOf(showArt, epArt, farArt), hits.toList())

            assertTrue(descendants(root).first { it.contentDescription == "Подписки" }.performClick())
            layout(root)
            assertTrue(row(root, series).performClick())
            layout(root)
            await("Podcast detail must show unique episode artwork without duplicating its header cover") {
                pixel(row(root, first)) == Color.RED && pixel(row(root, fallback)) == null
            }
            assertTrue(descendants(root).filterIsInstance<Design.Artwork>().any { pixel(it) == Color.BLUE })
            snapshot(root, "12-podcast-row-artwork-synthetic.png")
            assertEquals(listOf(showArt, epArt, farArt), hits.toList())
            assertFalsePlayback(ui)
        }
    }

    private fun assertFalsePlayback(ui: MainActivity) {
        assertTrue(!ui.player.playing && !ui.player.loading)
    }

    @Test fun decodeRejectsTruncatedAndOversizedImagesAndSubsamplesLargeCovers() {
        assertNull(ArtworkLoader.decode("invalid".toByteArray()))
        assertNull(ArtworkLoader.decode(png(1, 1, Color.RED)))
        assertNull(ArtworkLoader.decode(png(4097, 16, Color.RED)))
        val bitmap = requireNotNull(ArtworkLoader.decode(png(2048, 1024, Color.GREEN)))
        assertEquals(512, bitmap.width)
        assertEquals(256, bitmap.height)
        assertEquals(Color.GREEN, bitmap.getPixel(0, 0))
        bitmap.recycle()
    }
}
