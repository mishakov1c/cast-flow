// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype

import android.app.AlertDialog
import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.RadioButton
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowAlertDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w320dp-h640dp-mdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class FeedRefreshTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val runtime get() = PlaybackRuntime.get(context)
    private val store get() = runtime.store
    private val downloads get() = EpisodeDownloads.get(context)
    private val old = Podcast.Episode(Samples.FEED, "Шоу", "Первый", Samples.TRACK, 123, 1)
    private val other = Podcast.Episode("https://example.invalid/b.xml", "Другая", "Ранее", "https://example.invalid/b.mp3", 10, 1)

    private fun save(ep: Podcast.Episode) = store.save(Podcast(ep.source, ep.show, listOf(ep)), false)
    private fun views(v: View): Sequence<View> = sequence {
        yield(v)
        if (v is ViewGroup) for (i in 0 until v.childCount) yieldAll(views(v.getChildAt(i)))
    }

    @Test fun scheduleIsOptInAndCanBeReplacedAndRemovedFromSettings() {
        val scheduler = context.getSystemService(JobScheduler::class.java)
        assertEquals(FeedSchedule(), FeedSchedule.read(context))
        Robolectric.buildActivity(MainActivity::class.java).setup().use { c ->
            val app = c.get()
            repeat(400) {
                if (!app.ready) {
                    shadowOf(Looper.getMainLooper()).idleFor(20, TimeUnit.MILLISECONDS)
                    Thread.sleep(5)
                }
            }
            assertTrue(app.ready)
            assertFalse(runtime.canRefreshFeeds())
            assertNull(scheduler.getPendingJob(FeedSchedule.ID))
            val root = app.requireViewById<View>(android.R.id.content)
            assertTrue(views(root).first { it.contentDescription == "Настройки" }.performClick())
            fun choose(hours: Int, metered: Boolean = false) {
                assertTrue(views(root).first { it.contentDescription?.startsWith("Автообновление RSS") == true }.performClick())
                val dialog = ShadowAlertDialog.getLatestAlertDialog()
                val items = views(requireNotNull(dialog.window).decorView)
                val option = items.filterIsInstance<RadioButton>().first { it.text.toString() == FeedSchedule(hours).description() }
                option.performClick()
                assertTrue(option.isChecked)
                val net = items.filterIsInstance<CheckBox>().single()
                assertEquals(hours != 0, net.isEnabled)
                if (metered) net.isChecked = false
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
                shadowOf(Looper.getMainLooper()).idle()
            }
            choose(6)
            val job = requireNotNull(scheduler.getPendingJob(FeedSchedule.ID))
            assertTrue(job.isPeriodic && job.isPersisted && job.isRequireBatteryNotLow)
            assertEquals(TimeUnit.HOURS.toMillis(6), job.intervalMillis)
            assertEquals(FeedRefreshService::class.java.name, job.service.className)
            assertEquals(JobInfo.NETWORK_TYPE_UNMETERED, job.networkType)
            choose(3, metered = true)
            assertEquals(FeedSchedule(3, false), FeedSchedule.read(app))
            assertEquals(1, scheduler.allPendingJobs.count { it.id == FeedSchedule.ID })
            assertEquals(JobInfo.NETWORK_TYPE_ANY, requireNotNull(scheduler.getPendingJob(FeedSchedule.ID)).networkType)
            choose(0)
            assertNull(scheduler.getPendingJob(FeedSchedule.ID))
            assertEquals(0, FeedSchedule.read(context).hours)
        }
    }

    @Test fun failedFeedDoesNotBlockNextOrLoseListenedPositionAndRepeatIsIdempotent() {
        save(old)
        save(other)
        store.position(old, 12_300)
        assertTrue(store.markListened(old, true))
        val urls = java.util.Collections.synchronizedList(mutableListOf<String>())
        val xml = Samples.rss(Samples.SONG + Samples.SONG.replace("1.mp3", "2.mp3"))
        val transport = Transport { url ->
            urls.add(url.toString())
            Samples.Connection(url, xml).apply { if (url.toString() == other.source) status = 503 }
        }
        val batch = FeedBatch(runtime, downloads, transport, null) { true }
        repeat(2) {
            val result = requireNotNull(batch.run(0))
            assertEquals(2, result.total)
            assertEquals(1, result.updated)
            assertEquals(1, result.failed)
            assertEquals(if (it == 0) 1 else 0, result.episodes.size)
            val state = store.load()
            assertEquals(3, state.feed.size)
            assertEquals(12_300, state.position(old))
            assertTrue(state.listenedTo(old))
            assertEquals("Ранее", state.shows.getValue(other.source).episodes.single().title)
            assertEquals(0, downloads.pending())
        }
        assertEquals(mapOf(old.source to 2, other.source to 2), urls.groupingBy { it }.eachCount())
    }

    @Test fun backgroundUsesConditionalRequestsAndDoesNotReadUnchangedRssBody() {
        save(old)
        val count = java.util.concurrent.atomic.AtomicInteger()
        val bodyReads = java.util.concurrent.atomic.AtomicInteger()
        val transport = Transport { url ->
            // HttpURLConnection returns the same status for repeated getResponseCode calls.
            val request = count.incrementAndGet()
            object : Samples.Connection(url, Samples.rss(Samples.SONG + Samples.SONG.replace("1.mp3", "2.mp3"))) {
                override fun getHeaderField(name: String): String? =
                    if (name.equals("ETag", true)) "\"stable\"" else super.getHeaderField(name)
                override fun getResponseCode(): Int {
                    return if (request == 1) {
                        assertNull(getRequestProperty("If-None-Match")); 200
                    } else {
                        assertEquals("\"stable\"", getRequestProperty("If-None-Match")); 304
                    }
                }
                override fun getInputStream(): java.io.InputStream {
                    bodyReads.incrementAndGet()
                    return super.getInputStream()
                }
            }
        }
        val batch = FeedBatch(runtime, downloads, transport, null) { true }
        assertEquals(1, batch.run(0)?.updated)
        val unchanged = requireNotNull(batch.run(0))
        assertEquals(1, unchanged.unchanged)
        assertTrue(unchanged.episodes.isEmpty())
        assertEquals(2, count.get())
        assertEquals(1, bodyReads.get())
        assertEquals(2, store.load().feed.size)
    }

    @Test fun noRequestWhenStoppedOrMeteredAndLateResultCannotOverwrite() {
        save(old)
        var active = true
        var requests = 0
        val transport = Transport { url ->
            requests++
            active = false
            Samples.Connection(url, Samples.rss())
        }
        assertNull(FeedBatch(runtime, downloads, transport, old) { false }.run(0))
        assertNull(FeedBatch(runtime, downloads, transport, old, { false }) { true }.run(0))
        assertEquals(0, requests)
        assertNull(FeedBatch(runtime, downloads, transport, old) { active }.run(0))
        assertEquals(1, requests)
        assertEquals("Первый", store.load().feed.single().title)
        assertEquals(0L, runtime.feedRevision)
    }

    @Test fun deletedSubscriptionIsNeverRecreatedByDelayedResponse() {
        save(old)
        val transport = Transport { url ->
            store.remove(old.source)
            Samples.Connection(url, Samples.rss())
        }
        val result = FeedBatch(runtime, downloads, transport, old) { true }.run(0)
        assertEquals(0, result?.updated)
        assertTrue(store.load().shows.isEmpty())
    }

    @Test fun oldPlayingAndQueuedItemsSurviveFeedTruncation() {
        val queued = Podcast.Episode(old.source, old.show, "В очереди", "https://example.invalid/pending.mp3", 20, 1)
        store.save(Podcast(old.source, old.show, listOf(old, queued)), false)
        val transport = Transport { url ->
            assertEquals(old.source, url.toString())
            Samples.Connection(url, Samples.rss(Samples.SONG.replace("1.mp3", "new.mp3")))
        }
        assertTrue(downloads.enqueue(queued, transport))
        try {
            assertEquals(1, FeedBatch(runtime, downloads, transport, old) { true }.run(0)?.updated)
            val feed = store.load().feed
            assertEquals(3, feed.size)
            assertTrue(feed.any { it.same(old) })
            assertTrue(feed.any { it.same(queued) })
        } finally { downloads.cancel(queued) }
    }
}
