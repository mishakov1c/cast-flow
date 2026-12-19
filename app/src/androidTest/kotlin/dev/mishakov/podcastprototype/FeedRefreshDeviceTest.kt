// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype

import android.app.job.JobScheduler
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Synthetic RSS only. Force dispatch to verify the Android service, not the periodic delay. */
@RunWith(AndroidJUnit4::class)
class FeedRefreshDeviceTest {
    private val probe = InstrumentationRegistry.getInstrumentation()
    private val context get() = probe.targetContext

    private fun shell(command: String) =
        ParcelFileDescriptor.AutoCloseInputStream(probe.uiAutomation.executeShellCommand(command)).use {
            it.bufferedReader().readText().trim()
        }

    @Test fun scheduledFeedDispatchAppliesOneNewEpisodeAndStopsWhenDisabled() {
        assertEquals("1", shell("getprop ro.kernel.qemu"))
        assertEquals("dev.mishakov.podcastprototype", context.packageName)
        val source = "https://example.invalid/scheduled.xml"
        val audio = "https://example.invalid/new.mp3"
        val xml = """<rss version="2.0"><channel><title>Новости</title><item><title>Новый выпуск</title>
            <enclosure url="$audio" type="audio/mpeg" length="300"/></item></channel></rss>""".toByteArray()
        val calls = AtomicInteger()
        lateinit var runtime: PlaybackRuntime
        probe.runOnMainSync { runtime = PlaybackRuntime.get(context) }
        val scheduler = context.getSystemService(JobScheduler::class.java)
        val original = runtime.feedTransport
        val prefs = FeedSchedule.prefs(context)
        assertEquals(0, FeedSchedule.read(context).hours)
        assertNull(scheduler.getPendingJob(FeedSchedule.ID))
        assertTrue(runtime.store.opmlSubscriptions().isEmpty())
        try {
            runtime.feedTransport = Transport { url ->
                check(url.toString() == source)
                calls.incrementAndGet()
                object : HttpURLConnection(url) {
                    override fun getResponseCode() = 200
                    override fun getContentType() = "application/rss+xml"
                    override fun getContentLengthLong() = xml.size.toLong()
                    override fun getInputStream() = ByteArrayInputStream(xml)
                    override fun connect() = Unit
                    override fun disconnect() = Unit
                    override fun usingProxy() = false
                }
            }
            assertEquals(1, runtime.store.addOpmlSubscriptions(listOf(Opml.Feed(source, "Новости"))))
            assertTrue(FeedSchedule(6, false).applyTo(context))
            val job = requireNotNull(scheduler.getPendingJob(FeedSchedule.ID))
            assertTrue(job.isPeriodic && job.isPersisted && job.isRequireBatteryNotLow)
            assertEquals(0, calls.get())
            val output = shell("cmd jobscheduler run -f " + context.packageName + " " + FeedSchedule.ID)
            val end = SystemClock.elapsedRealtime() + 20_000
            while (prefs.getLong("last", 0) == 0L && SystemClock.elapsedRealtime() < end) SystemClock.sleep(100)
            assertEquals("Android job dispatch: $output", 1, prefs.getInt("updated", -1))
            assertEquals(1, calls.get())
            assertTrue(FeedSchedule().applyTo(context))
            assertNull(scheduler.getPendingJob(FeedSchedule.ID))
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                var ready = false
                val deadline = SystemClock.elapsedRealtime() + 10_000
                while (!ready && SystemClock.elapsedRealtime() < deadline) {
                    scenario.onActivity { ready = it.ready }
                    if (!ready) SystemClock.sleep(50)
                }
                assertTrue(ready)
                scenario.onActivity { app ->
                    val ep = app.library.feed.single()
                    assertEquals("Новый выпуск", ep.title)
                    assertEquals(audio, ep.audio)
                    assertEquals(TransferMode.NONE, app.downloads.view(ep).mode)
                    assertFalse(app.player.playing)
                }
            }
            assertEquals(1, calls.get())
        } finally {
            FeedSchedule().applyTo(context)
            runtime.feedTransport = original
            runtime.disk.submit { runtime.store.remove(source) }.get()
            prefs.edit().clear().commit()
        }
    }
}
