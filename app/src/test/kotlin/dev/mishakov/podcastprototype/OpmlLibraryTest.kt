// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype

import android.content.Context
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class OpmlLibraryTest {
    @Test fun confirmAddsOnlyNewPodcastRowsAndReopensWithoutLosingProgress() {
        val app: Context = RuntimeEnvironment.getApplication()
        val original = Rss.parse(Samples.FEED, Samples.rss().toByteArray())
        val current = original.episodes.single()
        val imported = Opml.Feed("https://new.example/rss?key=k", "New subscription")
        Library(app).use { library ->
            library.save(original, false)
            library.position(current, 3_000)
            assertEquals(1, library.addOpmlSubscriptions(listOf(Opml.Feed(original.source, "Do not replace"), imported)))
            assertEquals(0, library.addOpmlSubscriptions(listOf(imported)))
        }
        Library(app).use { library ->
            val state = library.load()
            assertEquals(original.title, state.shows.getValue(original.source).title)
            assertEquals(3_000, state.position(current))
            assertTrue(state.shows.getValue(imported.url).episodes.isEmpty())
            assertEquals(setOf(original.source, imported.url), library.opmlSubscriptions().map { it.url }.toSet())
        }
    }

    @Test fun invalidAdditionRollsBackEarlierRows() {
        val app: Context = RuntimeEnvironment.getApplication()
        Library(app).use { library ->
            val valid = Opml.Feed("https://new.example/rss", "New")
            assertThrows(Problem::class.java) {
                library.addOpmlSubscriptions(listOf(valid, Opml.Feed("http://bad.example/rss", "Invalid")))
            }
            assertTrue(library.opmlSubscriptions().isEmpty())
        }
    }
}
