// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DownloadOrderTest {
    private val a = sample("a")
    private val b = sample("b")
    private val c = sample("c")
    private fun sample(key: String) = Podcast.Episode("https://example.invalid/feed.xml", "Synthetic",
        key, "https://example.invalid/$key.wav", 60, 1)

    @Test fun oldestDownloadedEpisodeHasAFollowingItemEvenWhenRssIsNewestFirst() {
        val app = RuntimeEnvironment.getApplication()
        val feed = "https://example.invalid/download-date.xml"
        val newest = Podcast.Episode(feed, "Synthetic", "New", "https://example.invalid/new.wav", 60, 3)
        val middle = Podcast.Episode(feed, "Synthetic", "Middle", "https://example.invalid/middle.wav", 60, 2)
        val oldest = Podcast.Episode(feed, "Synthetic", "Old", "https://example.invalid/old.wav", 60, 1)
        // The library feeds the Downloads shelf in descending publication order.
        // Playing the oldest manually must continue to the middle, not stop.
        assertEquals(middle, DownloadOrder(app).adjacent(listOf(newest, middle, oldest), oldest))
    }
    @Test fun localOrderSurvivesReopenAndOnlyAdvancesToAnExistingNextFile() {
        val app = RuntimeEnvironment.getApplication()
        val initial = listOf(a, b, c)
        val order = DownloadOrder(app)
        assertTrue(order.changeMode(DownloadOrder.Mode.MANUAL))
        assertTrue(order.replace(requireNotNull(order.move(initial, episodeKey(c), episodeKey(a)))))
        val reopened = DownloadOrder(app)
        assertEquals(listOf(c, a, b), reopened.ordered(initial))
        assertEquals(a, reopened.adjacent(initial, c))
        assertEquals(b, reopened.adjacent(listOf(b, c), c))
        assertNull(reopened.adjacent(initial, b))
        assertEquals(b, reopened.adjacent(initial, c) { it.same(a) })
        assertNull(reopened.adjacent(initial, c) { it.same(a) || it.same(b) })
        assertEquals(DownloadOrder.Mode.MANUAL, reopened.mode)
        assertTrue(reopened.changeMode(DownloadOrder.Mode.NEWEST))
        assertEquals(DownloadOrder.Mode.NEWEST, DownloadOrder(app).mode)
        assertTrue(reopened.changeMode(DownloadOrder.Mode.OLDEST))
        assertTrue(reopened.changeMode(DownloadOrder.Mode.MANUAL))
        assertEquals(listOf(c, a, b), DownloadOrder(app).ordered(initial))
        assertNull(reopened.adjacent(listOf(a, b), c))
    }

    @Test fun existingManualRanksAreNotRewrittenWhenModeIsMissingAfterUpgrade() {
        val app = RuntimeEnvironment.getApplication()
        val preferences = app.getSharedPreferences("download-order", android.content.Context.MODE_PRIVATE)
        val legacy = org.json.JSONArray(listOf(episodeKey(b), episodeKey(c), episodeKey(a))).toString()
        assertTrue(preferences.edit().putString("ids", legacy).remove("mode").commit())
        val upgraded = DownloadOrder(app)
        assertEquals(DownloadOrder.Mode.OLDEST, upgraded.mode)
        assertEquals(legacy, preferences.getString("ids", ""))
        assertTrue(upgraded.changeMode(DownloadOrder.Mode.NEWEST))
        assertEquals(legacy, preferences.getString("ids", ""))
        assertTrue(upgraded.changeMode(DownloadOrder.Mode.MANUAL))
        assertEquals(listOf(b, c, a), DownloadOrder(app).ordered(listOf(a, b, c)))
        assertEquals(legacy, preferences.getString("ids", ""))
    }
    @Test fun dateModesKeepUnknownDatesLastAndIdenticalTiesInBothDirections() {
        val app = RuntimeEnvironment.getApplication()
        fun episode(key: String, published: Long) =
            Podcast.Episode("https://example.invalid/date.xml", "Dates", key,
                "https://example.invalid/$key.wav", 60, published)
        val old = episode("old", 1)
        val new = episode("new", 3)
        val twins = listOf(episode("same1", 2), episode("same2", 2)).sortedBy(::episodeKey)
        val unknown = episode("unknown", 0)
        val feed = listOf(new, unknown, twins.last(), old, twins.first())
        val order = DownloadOrder(app)
        assertEquals(DownloadOrder.Mode.OLDEST, order.mode)
        assertEquals(listOf(old) + twins + listOf(new, unknown), order.ordered(feed))
        assertTrue(order.changeMode(DownloadOrder.Mode.NEWEST))
        assertEquals(listOf(new) + twins + listOf(old, unknown), order.ordered(feed.reversed()))
        assertEquals(new, order.ordered(feed).first())
        assertNull(order.move(feed, episodeKey(new), episodeKey(old)))
    }
    @Test fun newFilesAppearAtEndAndExplicitRemovalDropsItsSavedRank() {
        val app = RuntimeEnvironment.getApplication()
        val order = DownloadOrder(app)
        assertTrue(order.changeMode(DownloadOrder.Mode.MANUAL))
        assertTrue(order.replace(requireNotNull(order.move(listOf(a, b), episodeKey(b), episodeKey(a)))))
        assertEquals(listOf(b, a, c), order.ordered(listOf(c, a, b)))
        assertTrue(order.forget(b))
        // Only saved a outranks unsorted new files; their original appearance order is stable.
        assertEquals(listOf(a, c, b), DownloadOrder(app).ordered(listOf(c, b, a)))
        assertNull(order.move(listOf(a), episodeKey(a), episodeKey(b)))
    }
}
