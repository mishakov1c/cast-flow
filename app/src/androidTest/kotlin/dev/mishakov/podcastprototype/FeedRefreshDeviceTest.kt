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

    @Test fun actualScheduledRefreshUsesValidatorAndPostsOnlyOneNewEpisodeNotice() {
        val source = "https://example.invalid/notice.xml"
        val manager = context.getSystemService(android.app.NotificationManager::class.java)
        val prefs = FeedSchedule.prefs(context)
        lateinit var runtime: PlaybackRuntime
        probe.runOnMainSync { runtime = PlaybackRuntime.get(context) }
        val original = runtime.feedTransport
        val calls = AtomicInteger()
        val bodies = AtomicInteger()
        val old = Podcast.Episode(source, "Новости", "Раньше", "https://example.invalid/old.mp3", 10, 1)
        val xml = """<rss version="2.0"><channel><title>Новости</title><item><title>Раньше</title>
            <enclosure url="https://example.invalid/old.mp3" type="audio/mpeg" length="300"/></item>
            <item><title>Сегодня</title><guid>new</guid><enclosure url="https://example.invalid/today.mp3" type="audio/mpeg"
            length="300"/></item></channel></rss>""".toByteArray()
        fun waitFor(condition: () -> Boolean) {
            val deadline = SystemClock.elapsedRealtime() + 20_000
            while (!condition() && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(50)
            assertTrue("Scheduled check: requests=${calls.get()}, bodies=${bodies.get()}, last=${prefs.getLong("last", 0L)}, " +
                "updated=${prefs.getInt("updated", -1)}, unchanged=${prefs.getInt("unchanged", -1)}, " +
                "failed=${prefs.getInt("failed", -1)}, notificationsAllowed=${manager.areNotificationsEnabled()}", condition())
        }
        try {
            probe.uiAutomation.grantRuntimePermission(context.packageName, android.Manifest.permission.POST_NOTIFICATIONS)
            EpisodeAlerts.setNewEnabled(context, true)
            manager.cancel(EpisodeAlerts.ID)
            runtime.store.save(Podcast(source, "Новости", listOf(old)), false)
            runtime.feedTransport = Transport { url ->
                check(url.toString() == source)
                // Transport may read the HTTP status twice; a single connection must not change status.
                val request = calls.incrementAndGet()
                object : HttpURLConnection(url) {
                    override fun getResponseCode(): Int = if (request == 1) {
                        check(getRequestProperty("If-None-Match") == null); 200
                    } else {
                        check(getRequestProperty("If-None-Match") == "\"news\""); 304
                    }
                    override fun getHeaderField(name: String): String? = if (name.equals("ETag", true)) "\"news\"" else null
                    override fun getContentType() = "application/rss+xml"
                    override fun getContentLengthLong() = xml.size.toLong()
                    override fun getInputStream(): ByteArrayInputStream {
                        bodies.incrementAndGet()
                        return ByteArrayInputStream(xml)
                    }
                    override fun connect() = Unit
                    override fun disconnect() = Unit
                    override fun usingProxy() = false
                }
            }
            assertTrue(FeedSchedule(1, false).applyTo(context))
            shell("cmd jobscheduler run -f " + context.packageName + " " + FeedSchedule.ID)
            waitFor { manager.activeNotifications.any { it.id == EpisodeAlerts.ID } }
            val notification = manager.activeNotifications.single { it.id == EpisodeAlerts.ID }.notification
            assertEquals("Новый выпуск", notification.extras.getCharSequence(android.app.Notification.EXTRA_TITLE).toString())
            assertEquals("Сегодня", notification.extras.getCharSequence(android.app.Notification.EXTRA_TEXT).toString())
            assertEquals(EpisodeAlerts.CHANNEL, notification.channelId)
            assertNotNull(notification.contentIntent)
            val first = prefs.getLong("last", 0L)
            manager.cancel(EpisodeAlerts.ID)
            // Wait for the OS job to finish before explicitly dispatching the same job again.
            waitFor { !context.getSystemService(JobScheduler::class.java).allPendingJobs.isEmpty() }
            SystemClock.sleep(600)
            shell("cmd jobscheduler run -f " + context.packageName + " " + FeedSchedule.ID)
            waitFor { prefs.getLong("last", 0L) > first && prefs.getInt("unchanged", 0) == 1 }
            assertEquals(2, calls.get())
            assertEquals(1, bodies.get())
            assertFalse(manager.activeNotifications.any { it.id == EpisodeAlerts.ID })
            assertEquals(2, runtime.store.load().feed.size)
        } finally {
            FeedSchedule().applyTo(context)
            runtime.feedTransport = original
            runtime.disk.submit { runtime.store.remove(source) }.get()
            prefs.edit().clear().commit()
            manager.cancel(EpisodeAlerts.ID)
        }
    }
}
