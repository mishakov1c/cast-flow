// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import android.os.Looper
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@LooperMode(LooperMode.Mode.PAUSED)
class NewEpisodeAlertsTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val source = "https://example.invalid/news.xml"
    private fun episode(id: String, published: Long, audio: String = id) =
        Podcast.Episode(source, "Новости", "Выпуск $id", "https://example.invalid/$audio.mp3",
            180, published, "", "", "", id)
    private fun feed(vararg items: Podcast.Episode) = Podcast(source, "Новости", items.toList())

    @Test fun historySurvivesRssRotationAndRelaunchAndDoesNotNotifyBackfillOrExistingGuid() {
        val a = episode("a", 10)
        val b = episode("b", 20)
        val c = episode("c", 30)
        val d = episode("d", 40)
        val earlier = episode("earlier", 5)
        val tag = FeedValidator(source, "\"v1\"", null)
        fun commit(store: Library, show: Podcast): List<Podcast.Episode> {
            val before = requireNotNull(store.refreshSnapshot(source))
            return requireNotNull(store.commitRefreshDetailed(source, before, FeedRead(show, tag)) { false }).episodes
        }
        Library(context).use { store ->
            store.save(feed(a, b), false)
            assertEquals(listOf("c"), commit(store, feed(b, c, earlier)).map { it.guid })
            assertTrue(commit(store, feed(episode("c", 30, "moved"), b)).isEmpty())
            assertEquals(listOf("d"), commit(store, feed(d)).map { it.guid })
        }
        Library(context).use { store ->
            assertTrue(commit(store, feed(d, c, a, earlier)).isEmpty())
            val before = requireNotNull(store.refreshSnapshot(source))
            assertEquals(FeedCommit(RefreshOutcome.UNCHANGED),
                store.commitRefreshDetailed(source, before, FeedRead(null, tag)) { false })
            store.remove(source)
            store.save(feed(a), false)
            assertEquals(listOf("d"), commit(store, feed(d)).map { it.guid })
        }
    }

    @Test fun importedSubscriptionGetsBaselineWithoutHistoricalPush() {
        Library(context).use { store ->
            store.addOpmlSubscriptions(listOf(Opml.Feed(source, "Новости")))
            val before = requireNotNull(store.refreshSnapshot(source))
            val baseline = store.commitRefreshDetailed(source, before, FeedRead(feed(episode("a", 1)), null)) { false }
            assertTrue(requireNotNull(baseline).episodes.isEmpty())
            val next = store.commitRefreshDetailed(source, requireNotNull(store.refreshSnapshot(source)),
                FeedRead(feed(episode("b", 2)), null)) { false }
            assertEquals(listOf("b"), requireNotNull(next).episodes.map { it.guid })
        }
    }

    @Test fun nativeNoticeUsesSeparateChannelAndAggregatesSeveralEpisodes() {
        val manager = context.getSystemService(NotificationManager::class.java)
        val one = episode("one", 10)
        val two = episode("two", 20)
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        EpisodeAlerts.setNewEnabled(context, true)
        EpisodeAlerts.postNew(context, listOf(one, one))
        val single = manager.activeNotifications.single { it.id == EpisodeAlerts.ID }.notification
        assertEquals("Новый выпуск", single.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertEquals(EpisodeAlerts.CHANNEL, single.channelId)
        val singleIntent = shadowOf(single.contentIntent).savedIntent
        assertEquals(episodeKey(one), EpisodeAlerts.target(singleIntent))
        EpisodeAlerts.postNew(context, listOf(one, two, one))
        val multiple = manager.activeNotifications.single { it.id == EpisodeAlerts.ID }.notification
        assertEquals("Новые выпуски · 2", multiple.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertEquals(EpisodeAlerts.FEED, EpisodeAlerts.target(shadowOf(multiple.contentIntent).savedIntent))
        EpisodeAlerts.setNewEnabled(context, false)
        EpisodeAlerts.postNew(context, listOf(one))
        assertFalse(manager.activeNotifications.any { it.id == EpisodeAlerts.ID })
        EpisodeAlerts.setNewEnabled(context, true)
        shadowOf(context).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        EpisodeAlerts.postNew(context, listOf(one))
        assertFalse(manager.activeNotifications.any { it.id == EpisodeAlerts.ID })
    }

    @Test fun tappingAnEpisodeOpensItsPageWithoutStartingPlayback() {
        val runtime = PlaybackRuntime.get(context)
        val ep = episode("tap", 1)
        runtime.store.save(feed(ep), false)
        val pending = EpisodeAlerts.openEpisode(context, ep)
        val intent = shadowOf(pending).savedIntent
        Robolectric.buildActivity(MainActivity::class.java, intent).setup().use { controller ->
            val app = controller.get()
            repeat(400) {
                if (!app.ready) {
                    shadowOf(Looper.getMainLooper()).idleFor(20, TimeUnit.MILLISECONDS)
                    Thread.sleep(5)
                }
            }
            assertTrue(app.ready)
            assertEquals("tap", app.preview?.guid)
            assertFalse(app.player.playing)
            assertTrue(app.timeline)
        }
    }
}
