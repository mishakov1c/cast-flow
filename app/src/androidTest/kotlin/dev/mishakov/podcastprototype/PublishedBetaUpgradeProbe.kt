// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype

import android.content.Context
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith

/** Same-signature upgrade under a disposable certificate on the isolated CI emulator. */
@RunWith(AndroidJUnit4::class)
class PublishedBetaUpgradeProbe {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val ep = Podcast.Episode("https://example.invalid/published-beta.xml", "CI Beta Subscription",
        "CI previous episode", "https://example.invalid/published-beta.wav", 12, 1, "Synthetic fixture")
    private val data: ByteArray get() {
        val sampleCount = 12 * 8000
        val buffer = ByteBuffer.allocate(44 + sampleCount * 2).order(ByteOrder.LITTLE_ENDIAN)
        buffer.put("RIFF".toByteArray()).putInt(36 + sampleCount * 2).put("WAVEfmt ".toByteArray())
        buffer.putInt(16).putShort(1).putShort(1).putInt(8000).putInt(16000).putShort(2).putShort(16)
        buffer.put("data".toByteArray()).putInt(sampleCount * 2)
        repeat(sampleCount) { buffer.putShort((it % 100).toShort()) }
        return buffer.array()
    }

    private fun enabled() {
        check(InstrumentationRegistry.getArguments().getString("publishedBetaFixture") == "true")
        check(context.packageName == "dev.mishakov.awesomecast")
        // Match the independent shell gate without relying on arbitrary
        // manufacturer/model strings for stock Android emulator images.
        val qemu = ParcelFileDescriptor.AutoCloseInputStream(
            instrumentation.uiAutomation.executeShellCommand("getprop ro.kernel.qemu")
        ).bufferedReader().use { it.readText().trim() }
        check(qemu == "1") { "The guarded migration probe runs only on the CI emulator" }
    }

    @Suppress("DEPRECATION")
    private fun version() = context.packageManager.getPackageInfo(context.packageName, 0).versionName

    private fun digest(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)

    @Test fun prepareOnActualPreviousBeta() {
        enabled()
        val expected = requireNotNull(InstrumentationRegistry.getArguments().getString("previousBetaVersion"))
        val oldSchema = when (expected) {
            "0.2.0-beta.1" -> 2
            "0.2.0-beta.2" -> 3
            "0.2.0-beta.3", "0.2.0-beta.4", "0.2.0-beta.5" -> 4
            "0.2.0-beta.6" -> 5
            else -> error("Unexpected historical APK")
        }
        assertEquals(expected, version())
        val oldLabel = if (oldSchema == 2) "AwesomeCast Beta" else "Castflow"
        assertEquals(oldLabel, context.applicationInfo.loadLabel(context.packageManager).toString())
        val downloads = EpisodeDownloads.get(context)
        assertEquals(TransferMode.NONE, downloads.view(ep).mode)
        Library(context).use {
            assertEquals(oldSchema, it.readableDatabase.version)
            assertTrue(it.load().shows.isEmpty())
            it.save(Podcast(ep.source, ep.show, listOf(ep)), false)
            it.position(ep, 4100)
        }
        val data = data
        val fixture = Transport(Transport.Connector { url ->
            check(url.toString() == ep.audio)
            object : HttpURLConnection(url) {
                override fun getResponseCode() = 200
                override fun getContentType() = "audio/wav"
                override fun getContentLengthLong() = data.size.toLong()
                override fun getInputStream() = ByteArrayInputStream(data)
                override fun connect() = Unit
                override fun disconnect() = Unit
                override fun usingProxy() = false
            }
        })
        assertTrue(downloads.enqueue(ep, fixture))
        downloads.run(requireNotNull(downloads.next())) {}
        assertEquals(TransferMode.READY, downloads.view(ep).mode)
        assertTrue(context.getSharedPreferences("playback", Context.MODE_PRIVATE).edit().putInt("speed10", 21).commit())
    }

    @Test fun updateRetainsOfflineBytesPositionAndSpeedWithoutAutoplay() {
        enabled()
        assertEquals("0.2.0-beta.7", version())
        assertEquals("Castflow", context.applicationInfo.loadLabel(context.packageManager).toString())
        val downloads = EpisodeDownloads.get(context)
        assertEquals(TransferMode.READY, downloads.view(ep).mode)
        assertEquals(5, Library(context).use { it.readableDatabase.version })
        val savedCopy = downloads.offline(ep)
        assertNotNull(savedCopy)
        assertTrue(digest(data).contentEquals(digest(requireNotNull(savedCopy).readBytes())))
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            fun waitFor(message: String, check: (MainActivity) -> Boolean) {
                val end = SystemClock.elapsedRealtime() + 20_000
                while (SystemClock.elapsedRealtime() < end) {
                    var found = false
                    scenario.onActivity { found = check(it) }
                    if (found) return
                    SystemClock.sleep(65)
                }
                fail(message)
            }
            waitFor("Updated non-debuggable beta did not restore the selected synthetic item") {
                it.ready && ep.same(it.player.episode)
            }
            scenario.onActivity {
                assertFalse("The upgrade cannot infer listened status from a saved position", it.library.listenedTo(ep))
                assertEquals(4100, it.library.position(ep))
                assertEquals(4100, it.player.position)
                assertEquals(21, it.player.speedTenths)
                assertFalse(it.player.playing || it.player.loading)
                assertEquals(ep.show, it.library.shows.getValue(ep.source).title)
                it.downloaded()
                it.play(ep)
            }
            waitFor("Updated non-debuggable beta could not play from the retained private file") {
                it.player.playing && it.player.error == null && it.player.position > 4300
            }
            scenario.onActivity { it.play(ep) }
        }
    }
}
