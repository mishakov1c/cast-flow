// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype

import android.app.AlertDialog
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import java.io.ByteArrayInputStream
import java.io.File
import java.net.HttpURLConnection
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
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

/** Takes new-brand screenshots without a real feed or revealing an account. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w392dp-h864dp-night-mdpi")
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CastflowScreenshotsTest {
    private fun descendants(view: View): Sequence<View> = sequence {
        if (view.visibility != View.VISIBLE) return@sequence
        yield(view)
        if (view is ViewGroup) for (i in 0 until view.childCount) yieldAll(descendants(view.getChildAt(i)))
    }

    private fun ready(app: MainActivity) {
        repeat(500) {
            shadowOf(Looper.getMainLooper()).idleFor(20, TimeUnit.MILLISECONDS)
            if (app.ready) return
            Thread.sleep(6)
        }
        fail("The Castflow module did not open on a fresh profile")
    }

    private fun snapshot(root: View, filename: String) {
        val directory = System.getProperty("podcast.test.snapshots") ?: return
        shadowOf(Looper.getMainLooper()).idleFor(80, TimeUnit.MILLISECONDS)
        assertTrue(root.width >= 380 && root.height >= 800)
        val bitmap = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
        try {
            root.draw(Canvas(bitmap))
            File(directory, filename).outputStream().use {
                assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally {
            bitmap.recycle()
        }
    }

    private fun label(root: View, text: String): TextView? = descendants(root).filterIsInstance<TextView>()
        .firstOrNull { it.text.toString() == text }

    @Test fun userFacingNameAndBrowserUseThePrivateCastflowReleasePage() {
        Robolectric.buildActivity(MainActivity::class.java).setup().use { c ->
            val app = c.get()
            ready(app)
            assertEquals("Castflow", app.applicationInfo.loadLabel(app.packageManager).toString())
            app.about()
            val dialog = ShadowAlertDialog.getLatestAlertDialog()
            assertNotNull(dialog)
            assertTrue(descendants(dialog.window!!.decorView).filterIsInstance<TextView>()
                .any { it.text.startsWith("Castflow 0.2.0-dev.castflow.1") })
            assertTrue(dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick())
            // AlertController posts its button callback to a Handler. Drain
            // the PAUSED test looper before observing the actual browser intent.
            shadowOf(Looper.getMainLooper()).idle()
            val opened = requireNotNull(shadowOf(app).nextStartedActivity) {
                "The About button did not start the external browser"
            }
            assertEquals(Intent.ACTION_VIEW, opened.action)
            assertTrue(opened.hasCategory(Intent.CATEGORY_BROWSABLE))
            assertEquals("https://github.com/mishakov1c/cast-flow/releases", opened.dataString)
        }
    }

    @Test fun downloadsAndTheFullPlayerFitOnATallPhone() {
        val context = RuntimeEnvironment.getApplication()
        val source = "https://example.invalid/city.xml"
        val show = "Город в наушниках"
        val first = Podcast.Episode(source, show, "Первый трамвай", "https://example.invalid/one.wav",
            1437, 1797235200000, "Небольшая прогулка по городу.")
        val second = Podcast.Episode(source, show, "Зачем городу тишина", "https://example.invalid/two.wav",
            1980, 1796630400000, "Где искать тишину в большом городе.")
        val frame = ByteBuffer.allocate(46).order(ByteOrder.LITTLE_ENDIAN)
        frame.put("RIFF".toByteArray()).putInt(38).put("WAVEfmt ".toByteArray()).putInt(16).putShort(1)
        frame.putShort(1).putInt(8000).putInt(16000).putShort(2).putShort(16).put("data".toByteArray())
        frame.putInt(2).putShort(0)
        val fixture = Transport(Transport.Connector { url ->
            check(url.toString() == first.audio || url.toString() == second.audio)
            object : HttpURLConnection(url) {
                override fun getResponseCode() = 200
                override fun getContentType() = "audio/wav"
                override fun getContentLengthLong() = frame.array().size.toLong()
                override fun getInputStream() = ByteArrayInputStream(frame.array())
                override fun connect() = Unit
                override fun disconnect() = Unit
                override fun usingProxy() = false
            }
        })
        Library(context).use { store ->
            store.save(Podcast(source, show, listOf(first, second)), false)
            store.position(first, 94_000)
        }
        val downloads = EpisodeDownloads.get(context)
        for (item in listOf(first, second)) {
            assertTrue(downloads.enqueue(item, fixture))
            downloads.run(requireNotNull(downloads.next())) {}
            assertEquals(TransferMode.READY, downloads.view(item).mode)
        }
        Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
            val app = controller.get()
            ready(app)
            val root = requireNotNull(app.findViewById<View>(android.R.id.content))
            app.downloaded()
            assertNotNull(label(root, "Загрузки"))
            assertEquals(2, descendants(root).filterIsInstance<TextView>().count { it.text == "Скачано" })
            snapshot(root, "07-downloads-tall.png")

            assertTrue(first.same(app.player.episode))
            app.player.setSpeed(14)
            app.fullPlayer()
            shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS)
            assertNotNull(label(root, "1,4×"))
            val bottom = requireNotNull(label(root, "Загрузка выпуска"))
            val bounds = Rect()
            assertTrue("The current tall illustration must show both full-player actions",
                bottom.getGlobalVisibleRect(bounds) && bounds.height() == bottom.height)
            snapshot(root, "08-player-tall.png")
        }
    }
}
