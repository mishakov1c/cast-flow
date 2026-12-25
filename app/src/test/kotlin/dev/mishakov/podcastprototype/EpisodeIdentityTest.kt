// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import java.io.File
import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class EpisodeIdentityTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val source = "https://example.invalid/identity-rss"
    private val title = "Звук города"
    private fun ep(id: String, guid: String = "", name: String = title, date: Long = 1768000000000,
                   length: Int = 120, page: String = "", from: String = source) =
        Podcast.Episode(from, "Подкаст", name, "https://example.invalid/$id.mp3", length, date,
            "Описание", "", page, guid)
    private fun feed(vararg episodes: Podcast.Episode) = Podcast(source, "Подкаст", episodes.toList())

    @Test fun parserPreservesOpaqueGuidCaseAndBoundsWithoutTruncating() {
        fun item(id: String, guid: String) =
            "<item><title>Одинаковое название</title><guid isPermaLink='false'>$guid</guid>" +
                "<enclosure type='audio/mpeg' url='https://example.invalid/$id.mp3'/></item>"
        fun parse(items: String) = Rss.parse(source,
            ("<rss version='2.0'><channel><title>Радио</title>$items</channel></rss>").toByteArray())
        val result = parse(item("one", "Opaque  ID") + item("two", "opaque  ID") +
            item("three", "Opaque  ID") + item("four", "x".repeat(4097)) +
            item("five", " x ") + item("six", "a<b/>b"))
        assertEquals(listOf("Opaque  ID", "opaque  ID", "", " x ", ""), result.episodes.map { it.guid })
        val collision = parse(item("same", "id-one") + item("same", "id-two"))
        assertEquals(2, collision.episodes.size)
        assertThrows(Problem::class.java) { parse(item("one","duplicate") +
            item("two","duplicate").replace("Одинаковое название","Другой выпуск")) }
        assertThrows(Problem::class.java) { parse(item("one","duplicate").replace("Одинаковое название","") +
            item("two","duplicate") + item("three","duplicate").replace("Одинаковое название","Другой выпуск")) }
    }

    @Test fun guidChangeUsesLatestNetworkUrlAndStableKeyAcrossRestart() {
        val first = ep("old", "Guid-1")
        val next = ep("new", "Guid-1", name = "Исправленный выпуск")
        Library(context).use { db ->
            db.save(feed(first), false)
            db.position(first, 12345)
            assertTrue(db.markListened(first, true))
            assertTrue(db.rememberAlias(source, "https://example.invalid/permanent-alias"))
            db.save(feed(next), true)
            val state = db.load()
            val current = state.feed.single()
            assertEquals(next.audio, current.audio)
            assertEquals(episodeKey(first), episodeKey(current))
            assertTrue(first.same(current))
            assertEquals(12345, state.position(current))
            assertTrue(state.listenedTo(current))
            // A playing stale object persists against its old stable anchor.
            db.position(first, 23456)
            assertTrue(db.markListened(first, false))
        }
        Library(context).use { db ->
            db.save(feed(next), true)
            val state = db.load()
            assertEquals("https://example.invalid/permanent-alias", state.rssAliases.keys.single())
            assertEquals(23456, state.position(state.feed.single()))
            assertFalse(state.listenedTo(state.feed.single()))
            assertEquals(next.audio, state.feed.single().audio)
            assertThrows(Problem::class.java) { db.save(feed(next, ep("conflict","Guid-1",name="Другой выпуск")), true) }
            assertEquals(next.audio, db.load().feed.single().audio)
        }
    }

    @Test fun distinctGuidAndSharedAudioRemainDistinctEvenWithEqualMetadata() {
        val a = ep("shared", "A")
        val b = ep("shared", "B")
        Library(context).use { db ->
            db.save(feed(a, b), false)
            val initial = db.load().feed
            assertEquals(2, initial.size)
            assertFalse(initial[0].same(initial[1]))
            assertNotEquals(episodeKey(initial[0]), episodeKey(initial[1]))
            assertEquals(a.audio, initial[1].audio)
            db.position(initial[0], 1200)
            db.position(initial[1], 8800)
            db.save(feed(ep("changed", "A"), b), true)
            val state = db.load()
            assertEquals(2, state.feed.size)
            assertEquals(1200, state.position(state.feed.first { it.guid == "A" }))
            assertEquals(8800, state.position(state.feed.first { it.guid == "B" }))
        }
    }

    @Test fun legacyDuplicatesWithTwoProtectedCopiesPreservePhysicalRowsAndUnmark() {
        val old = ep("old")
        val duplicate = ep("new")
        // Seed legacy rows directly: an older binary originally retained the old download.
        Library(context).use { db ->
            db.save(feed(old), false)
            db.writableDatabase.execSQL("INSERT INTO episodes(channel,audio,name,seconds,published,lastMs,touched,listened) VALUES(?,?,?,?,?,?,?,?)",
                arrayOf(source, duplicate.audio, title, 120, old.published, 8800, 500L, 1))
            db.writableDatabase.execSQL("UPDATE episodes SET lastMs=4200,touched=100 WHERE channel=? AND audio=?", arrayOf(source, old.audio))
            db.save(feed(ep("new", "stable")), true) { true }
            val state = db.load()
            assertEquals(1, state.feed.size)
            val current = state.feed.single()
            assertEquals(setOf(episodeKey(old), episodeKey(duplicate)), episodeKeys(current).toSet())
            assertEquals(8800, state.position(current))
            assertTrue(state.listenedTo(current))
            assertEquals(2, db.readableDatabase.rawQuery("SELECT COUNT(*) FROM episodes WHERE channel=?", arrayOf(source)).use {
                assertTrue(it.moveToFirst()); it.getInt(0)
            })
            // Stale hidden anchor routes to the canonical episode, even after collapse.
            db.position(duplicate, 9900)
            assertTrue(db.markListened(old, false))
        }
        Library(context).use { db ->
            db.save(feed(ep("third", "stable")), true) { true }
            val state = db.load()
            assertEquals(1, state.feed.size)
            assertEquals(9900, state.position(state.feed.single()))
            assertFalse(state.listenedTo(state.feed.single()))
            assertEquals(setOf(episodeKey(old),episodeKey(duplicate)), episodeKeys(state.feed.single()).toSet())
        }
    }

    @Test fun ambiguousOrConflictingLegacyNeverCollapse() {
        val a = ep("a")
        val b = ep("b")
        Library(context).use { db ->
            db.save(feed(a,b), false)
            db.position(a, 2000); db.position(b, 3000)
            db.save(feed(ep("c", "G")), true) { true }
            assertEquals(3, db.load().feed.size)
        }
        // A unique title alone, missing timestamps, or mismatched episode pages is not evidence.
        val missingDate = ep("missing", date = 0L)
        val different = ep("different", date = 0L)
        val prior = EpisodeIdentity.Stored(missingDate, missingDate.audio, 3, 1, 0)
        assertEquals(2, EpisodeIdentity.resolve(source, listOf(different), listOf(prior)) { false }.size)
        val pageA = ep("p1", page = "https://example.invalid/1")
        val pageB = ep("p2", "G", page = "https://example.invalid/2")
        assertEquals(2, EpisodeIdentity.resolve(source, listOf(pageB),
            listOf(EpisodeIdentity.Stored(pageA,pageA.audio,5,1,0))) { false }.size)
    }

    @Test fun guidScopedBySubscriptionAndNoMergeAcrossSources() {
        val a = ep("a", "same")
        val b = ep("a", "same", from = source + "2")
        Library(context).use { db ->
            db.save(feed(a), false)
            db.save(Podcast(b.source,b.show,listOf(b)), false)
            db.save(feed(ep("b","same")), true)
            val state = db.load()
            assertEquals(2,state.feed.size)
            assertNotEquals(episodeKey(state.feed[0]),episodeKey(state.feed[1]))
        }
    }

    @Test fun oldClientReplacementClearsSidecarAndInvalidatesValidator() {
        Library(context).use { db ->
            db.save(feed(ep("one","G")),false)
            val sql = db.writableDatabase
            sql.execSQL("UPDATE rss_snapshot SET endpoint=?,etag=? WHERE source=?",arrayOf(source,"\"etag\"",source))
            assertNotNull(db.refreshSnapshot(source)?.validator)
            // The old binary's full RSS replacement runs with foreign keys enabled.
            sql.delete("episodes","channel=?",arrayOf(source))
            sql.execSQL("INSERT INTO episodes(channel,audio,name,seconds,published) VALUES(?,?,?,?,?)",
                arrayOf(source,ep("two").audio,title,120,1768000000000L))
            assertNull(db.refreshSnapshot(source)?.validator)
            assertEquals(0,sql.rawQuery("SELECT COUNT(*) FROM episode_identity",null).use { it.moveToFirst();it.getInt(0) })
        }
        Library(context).use { db ->
            assertNull(db.refreshSnapshot(source)?.validator)
            val before = requireNotNull(db.refreshSnapshot(source))
            db.commitRefresh(source,before,FeedRead(feed(ep("two")),FeedValidator(source,"\"new\"",null))) { false }
            assertNotNull(db.refreshSnapshot(source)?.validator)
            assertEquals("",db.load().feed.single().guid)
        }
    }
    @Test fun preIdentitySnapshotForcesExactlyOneFullReadEvenWithoutGuid() {
        Library(context).use { db ->
            db.save(feed(ep("one")),false)
            val sql = db.writableDatabase
            // Reproduce the exact pre-identity schema-6 shape and a valid legacy AC-020 validator.
            sql.execSQL("DROP TABLE episode_identity")
            sql.execSQL("UPDATE rss_snapshot SET endpoint=?,etag=? WHERE source=?",
                arrayOf(source,"\"old-validator\"",source))
        }
        Library(context).use { db ->
            val before = requireNotNull(db.refreshSnapshot(source))
            assertNull(before.validator)
            assertEquals(RefreshOutcome.UPDATED, db.commitRefresh(source,before,
                FeedRead(feed(ep("one")),FeedValidator(source,"\"new-validator\"",null))) { false })
        }
        Library(context).use { db ->
            val before = requireNotNull(db.refreshSnapshot(source))
            assertNotNull(before.validator)
            assertEquals(RefreshOutcome.UNCHANGED, db.commitRefresh(source,before,
                FeedRead(null,before.validator)) { false })
        }
    }

}
