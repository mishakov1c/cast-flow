// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import android.os.Looper
import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@LooperMode(LooperMode.Mode.PAUSED)
class DownloadCompletionAlertsTest {
    private val context get() = RuntimeEnvironment.getApplication() as Application
    private val manager get() = context.getSystemService(NotificationManager::class.java)
    private val downloads get() = EpisodeDownloads.get(context)
    private val created = mutableListOf<Podcast.Episode>()
    private val bytes = byteArrayOf(1, 2, 3, 4)

    private fun episode(id: String) = Podcast.Episode(
        "https://example.invalid/download-notice/$id", "Подкаст",
        "Выпуск $id", "https://example.invalid/$id.mp3", 10, 1L
    ).also { created += it }

    private fun transport(status: Int = 200) = Transport { url ->
        object : HttpURLConnection(url) {
            override fun getResponseCode() = status
            override fun getContentType() = "audio/mpeg"
            override fun getContentLengthLong() = bytes.size.toLong()
            override fun getInputStream() = ByteArrayInputStream(bytes)
            override fun disconnect() = Unit
            override fun connect() = Unit
            override fun usingProxy() = false
        }
    }

    @Before fun configure() {
        EpisodeAlerts.visible = false
        EpisodeAlerts.setDownloadsEnabled(context, true)
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        manager.cancelAll()
    }

    @After fun cleanup() {
        created.forEach { downloads.delete(it) }
        manager.cancelAll()
        EpisodeAlerts.visible = false
    }

    private fun notices() =
        manager.activeNotifications.filter { it.id == DownloadCompletionAlerts.ID && it.tag != null }

    // Wait for the service's own drain-complete callback, not just file creation:
    // the worker removes its task before posting completion on the main looper.
    private fun drainService() {
        val controller = Robolectric.buildService(EpisodeDownloadService::class.java).create()
        val service = controller.get()
        try {
            service.onStartCommand(Intent(context, EpisodeDownloadService::class.java), 0, 1)
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
            do {
                shadowOf(Looper.getMainLooper()).idle()
                if (shadowOf(service).isStoppedBySelf && downloads.pending() == 0) return
                Thread.sleep(10)
            } while (System.nanoTime() < deadline)
            fail("Download service did not finish")
        } finally {
            controller.destroy()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test fun hiddenDownloadsPostOnlyCommittedEpisodesAndSurviveProgressRemoval() {
        val first = episode("one")
        val second = episode("two")
        val failed = episode("failed")
        val canceled = episode("canceled")
        assertTrue(downloads.enqueue(first, transport()))
        assertTrue(downloads.enqueue(failed, transport(503)))
        assertTrue(downloads.enqueue(second, transport()))
        assertTrue(downloads.enqueue(canceled, transport()))
        downloads.cancel(canceled)
        drainService()

        assertEquals(TransferMode.READY, downloads.view(first).mode)
        assertEquals(TransferMode.READY, downloads.view(second).mode)
        assertEquals(TransferMode.FAILED, downloads.view(failed).mode)
        assertEquals(TransferMode.NONE, downloads.view(canceled).mode)
        assertArrayEquals(bytes, downloads.offline(first)?.readBytes())
        val posted = notices()
        assertEquals(setOf(episodeKey(first), episodeKey(second)), posted.map { it.tag }.toSet())
        for (notice in posted) {
            assertEquals(DownloadCompletionAlerts.CHANNEL, notice.notification.channelId)
            assertEquals("Выпуск скачан", notice.notification.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
            assertNotNull(notice.notification.contentIntent)
            assertTrue(notice.notification.flags and Notification.FLAG_AUTO_CANCEL != 0)
        }
        assertFalse(manager.activeNotifications.any { it.id == 8311 && it.tag == null })
        assertFalse(downloads.enqueue(first, transport()))
        DownloadCompletionAlerts.post(context, first)
        assertEquals(2, notices().size) // same episode replaces only itself
    }

    @Test fun foregroundDisabledAndPermissionDeniedDoNotInterruptDownloads() {
        val foreground = episode("foreground")
        EpisodeAlerts.visible = true
        assertTrue(downloads.enqueue(foreground, transport()))
        drainService()
        assertEquals(TransferMode.READY, downloads.view(foreground).mode)
        assertTrue(notices().isEmpty())

        val disabled = episode("disabled")
        EpisodeAlerts.visible = false
        EpisodeAlerts.setDownloadsEnabled(context, false)
        assertTrue(downloads.enqueue(disabled, transport()))
        drainService()
        assertEquals(TransferMode.READY, downloads.view(disabled).mode)
        assertTrue(notices().isEmpty())

        val denied = episode("denied")
        EpisodeAlerts.setDownloadsEnabled(context, true)
        shadowOf(context).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        assertTrue(downloads.enqueue(denied, transport()))
        drainService()
        assertEquals(TransferMode.READY, downloads.view(denied).mode)
        assertTrue(notices().isEmpty())
    }

    @Test fun cancellationAndStaleTaskNeverReportNewCompletion() {
        val canceled = episode("running-cancel")
        assertTrue(downloads.enqueue(canceled, transport()))
        val canceledTask = requireNotNull(downloads.next())
        downloads.cancel(canceled)
        assertFalse(downloads.runWithResult(canceledTask) {})
        assertEquals(TransferMode.NONE, downloads.view(canceled).mode)

        val completed = episode("complete")
        assertTrue(downloads.enqueue(completed, transport()))
        val task = requireNotNull(downloads.next())
        assertTrue(downloads.runWithResult(task) {})
        assertFalse(downloads.runWithResult(task) {})
        assertEquals(TransferMode.READY, downloads.view(completed).mode)
        assertArrayEquals(bytes, downloads.offline(completed)?.readBytes())
        assertTrue(notices().isEmpty()) // direct historical/test runs are not service completions
    }
}
