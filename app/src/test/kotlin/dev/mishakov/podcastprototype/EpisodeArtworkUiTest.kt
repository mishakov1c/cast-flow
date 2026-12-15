// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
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

    @Test fun playerAndDescriptionPreferEpisodeAndCacheItForOfflineReopen() {
        val hits = CopyOnWriteArrayList<String>()
        fixture(hits, png(128, 128, Color.RED))
        seed()
        Robolectric.buildActivity(ArtworkActivity::class.java).setup().use { session ->
            val ui = session.get()
            await("Library not ready") { ui.ready }
            assertTrue("Launch/restore must not fetch artwork", hits.isEmpty())
            ui.fullPlayer()
            val root = ui.requireViewById<View>(android.R.id.content)
            await("Expanded player did not show episode art") { pixel(root) == Color.RED }
            assertEquals(listOf(epArt), hits.toList())
            val heading = descendants(root).filterIsInstance<TextView>()
                .first { it.text.toString() == "Описание выпуска" }
            assertTrue(heading.performClick())
            val dialog = ShadowAlertDialog.getLatestAlertDialog()
            val view = requireNotNull(dialog.window).decorView
            await("Real description dialog did not show the same episode art") { pixel(view) == Color.RED }
            assertTrue(descendants(view).filterIsInstance<TextView>().any { it.text.toString() == description })
            assertEquals(listOf(epArt), hits.toList())
            dialog.dismiss()
        }
        assertEquals(1, File(app.cacheDir, "podcast-art-v1").listFiles().orEmpty().size)
        Robolectric.buildActivity(ArtworkActivity::class.java).setup().use { reopened ->
            val ui = reopened.get()
            await("Library not ready on reopening") { ui.ready }
            ui.downloaded()
            ui.fullPlayer()
            val root = ui.requireViewById<View>(android.R.id.content)
            await("Offline shelf did not read the saved thumbnail") { pixel(root) == Color.RED }
        }
        assertEquals(listOf(epArt), hits.toList())
    }

    @Test fun invalidEpisodeImageFallsBackToShowWithoutRefetchOnDescription() {
        val hits = CopyOnWriteArrayList<String>()
        fixture(hits, "not an image".toByteArray())
        seed()
        Robolectric.buildActivity(ArtworkActivity::class.java).setup().use { session ->
            val ui = session.get()
            await("Library not ready") { ui.ready }
            ui.fullPlayer()
            val root = ui.requireViewById<View>(android.R.id.content)
            await("Expanded player did not fall back to the show cover") { pixel(root) == Color.BLUE }
            assertEquals(listOf(epArt, showArt), hits.toList())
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
            assertEquals(listOf(epArt, showArt), hits.toList())
            dialog.dismiss()
        }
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
