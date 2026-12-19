// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype

import android.app.Application
import android.database.sqlite.SQLiteConstraintException
import android.database.sqlite.SQLiteDatabase
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** A schema-v1 library written independently of the Kotlin helper. Synthetic entries only. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PrototypeCompatibilityTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()

    @Test
    fun javaSchemaReopensAndRefreshPreservesLastSelection() {
        val file = File(app.noBackupFilesDir, "subscriptions.db")
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            db.execSQL("CREATE TABLE podcasts(url TEXT PRIMARY KEY NOT NULL, name TEXT NOT NULL)")
            db.execSQL("CREATE TABLE episodes(channel TEXT NOT NULL REFERENCES podcasts(url) ON DELETE CASCADE," +
                " audio TEXT NOT NULL, name TEXT NOT NULL, seconds INTEGER NOT NULL, published INTEGER NOT NULL," +
                " lastMs INTEGER NOT NULL DEFAULT 0, touched INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(channel, audio))")
            db.execSQL("INSERT INTO podcasts VALUES(?,?)", arrayOf(Samples.FEED, "Previous name"))
            db.execSQL("INSERT INTO episodes VALUES(?,?,?,?,?,?,?)",
                arrayOf(Samples.FEED, Samples.TRACK, "Episode", 3723, 1, 45_000, 2))
            db.version = 1
        }
        Library(app).use { db ->
            val before = db.load()
            assertEquals("Previous name", before.shows.getValue(Samples.FEED).title)
            assertEquals(45_000, before.position(checkNotNull(before.last)))
            assertEquals("", before.last?.description)
            db.save(Rss.parse(Samples.FEED, Samples.rss().toByteArray()), true)
        }
        Library(app).use { db ->
            val after = db.load()
            assertEquals(6, db.readableDatabase.version)
            assertEquals("Студия & тест", after.shows.getValue(Samples.FEED).title)
            assertEquals(Samples.TRACK, after.last?.audio)
            assertEquals(45_000, after.position(checkNotNull(after.last)))
        }
    }

    @Test
    fun publishedV3SchemaPreservesListenedPositionAndRetainsOfflineArtworkAcrossRefresh() {
        val file = File(app.noBackupFilesDir, "subscriptions.db")
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            db.execSQL("CREATE TABLE podcasts(url TEXT PRIMARY KEY NOT NULL, name TEXT NOT NULL)")
            db.execSQL("CREATE TABLE episodes(channel TEXT NOT NULL REFERENCES podcasts(url) ON DELETE CASCADE," +
                " audio TEXT NOT NULL, name TEXT NOT NULL, seconds INTEGER NOT NULL, published INTEGER NOT NULL," +
                " lastMs INTEGER NOT NULL DEFAULT 0, touched INTEGER NOT NULL DEFAULT 0, description TEXT NOT NULL DEFAULT ''," +
                " listened INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(channel, audio))")
            db.execSQL("INSERT INTO podcasts VALUES(?,?)", arrayOf(Samples.FEED, "Saved show"))
            db.execSQL("INSERT INTO episodes VALUES(?,?,?,?,?,?,?,?,?)", arrayOf(
                Samples.FEED, Samples.TRACK, "Saved episode", 140, 2, 8_000, 3, "Description", 1))
            db.version = 3
        }
        val showArt = "https://images.example.org/show.png"
        val oldArt = "https://images.example.org/one.png"
        val newArt = "https://images.example.org/two.png"
        Library(app).use { db ->
            val migrated = db.load()
            val saved = checkNotNull(migrated.last)
            assertEquals(6, db.readableDatabase.version)
            assertEquals("", saved.artwork)
            assertEquals("", migrated.shows.getValue(Samples.FEED).artwork)
            assertEquals(8_000, migrated.position(saved))
            assertTrue(migrated.listenedTo(saved))
            assertEquals("Description", saved.description)
            val withArt = Podcast.Episode(saved.source, saved.show, saved.title, saved.audio, saved.seconds,
                saved.published, "", oldArt)
            db.save(Podcast(saved.source, saved.show, listOf(withArt), showArt), true)
            assertEquals(oldArt, db.load().last?.artwork)
            val next = Podcast.Episode(saved.source, saved.show, "New episode",
                "https://media.example.org/2.mp3", 80, 4, "", newArt)
            db.save(Podcast(saved.source, saved.show, listOf(next), showArt), true) { it.same(saved) }
        }
        Library(app).use { db ->
            val state = db.load()
            assertEquals(showArt, state.shows.getValue(Samples.FEED).artwork)
            assertEquals(listOf(newArt, oldArt), state.feed.map { it.artwork })
            val saved = checkNotNull(state.last)
            assertEquals(Samples.TRACK, saved.audio)
            assertEquals(8_000, state.position(saved))
            assertTrue(state.listenedTo(saved))
            assertEquals("Description", saved.description)
        }
    }

    @Test
    fun descriptionsPersistAndRefreshWithoutDetailsDoesNotEraseThem() {
        val base = Rss.parse(Samples.FEED, Samples.rss().toByteArray())
        val original = base.episodes.single()
        val withDescription = Podcast.Episode(original.source, original.show, original.title,
            original.audio, original.seconds, original.published, "First paragraph\n\nSecond paragraph")
        Library(app).use { db ->
            db.save(Podcast(base.source, base.title, listOf(withDescription)), false)
            db.position(withDescription, 12_000)
        }
        Library(app).use { db ->
            db.save(base, true)
            val saved = db.load()
            assertEquals(withDescription.description, saved.feed.single().description)
            assertEquals(12_000, saved.position(saved.feed.single()))
        }
    }

    @Test
    fun feedRefreshKeepsOnlyExplicitOfflineEpisodesMissingFromSource() {
        val source = Samples.FEED
        val kept = Podcast.Episode(source, "Old show", "Older", Samples.TRACK, 22, 5, "Kept")
        val dropped = Podcast.Episode(source, "Old show", "Dropped", "https://example.invalid/dropped.mp3", 32, 6)
        val incoming = Podcast.Episode(source, "New show", "Latest", "https://example.invalid/latest.mp3", 88, 7)
        Library(app).use { db ->
            db.save(Podcast(source, "Old show", listOf(kept, dropped)), false)
            db.position(kept, 12_000)
            db.save(Podcast(source, "New show", listOf(incoming)), true) { it.same(kept) }
            val saved = db.load()
            assertEquals(listOf(incoming.audio, kept.audio), saved.shows.getValue(source).episodes.map { it.audio })
            assertEquals("Kept", saved.last?.description)
            assertEquals(12_000, saved.position(checkNotNull(saved.last)))
        }
    }

    @Test
    fun failedRefreshRollsBackTheWholeLibraryTransaction() {
        val show = Rss.parse(Samples.FEED, Samples.rss().toByteArray())
        val episode = show.episodes.single()
        Library(app).use { db ->
            db.save(show, false)
            db.position(episode, 23_000)
            val invalid = Podcast(show.source, "Rejected replacement", listOf(episode, episode))
            assertThrows(SQLiteConstraintException::class.java) { db.save(invalid, true) }
        }
        Library(app).use { db ->
            val state = db.load()
            assertEquals(show.title, state.shows.getValue(show.source).title)
            assertTrue(state.feed.single().same(episode))
            assertEquals(23_000, state.position(episode))
        }
    }

    @Test fun listenedKeepsPositionAndSurvivesRefreshAndReopen() {
        val show = Rss.parse(Samples.FEED, Samples.rss().toByteArray())
        val episode = show.episodes.single()
        Library(app).use { db ->
            db.save(show, false)
            db.position(episode, 24_000)
            assertFalse(db.load().listenedTo(episode))
            assertTrue(db.markListened(episode, true))
            db.save(show, true)
        }
        Library(app).use { db ->
            var state = db.load()
            assertEquals(24_000, state.position(episode))
            assertTrue(state.listenedTo(episode))
            assertTrue(db.markListened(episode, false))
            state = db.load()
            assertFalse(state.listenedTo(episode))
            assertEquals(24_000, state.position(episode))
        }
    }

    @Test fun importedEmptySubscriptionCanRefreshButCannotBeAddedTwice() {
        val show = Rss.parse(Samples.FEED, Samples.rss().toByteArray())
        Library(app).use { db ->
            db.writableDatabase.execSQL("INSERT INTO podcasts(url,name) VALUES(?,?)", arrayOf(show.source, "OPML"))
            assertTrue(db.load().shows.getValue(show.source).episodes.isEmpty())
            assertEquals(Problem.DUPLICATE, assertThrows(Problem::class.java) { db.save(show, false) }.message)
            db.save(show, true)
            assertEquals(show.episodes.single().audio, db.load().shows.getValue(show.source).episodes.single().audio)
        }
    }

    @Test
    fun refreshKeepsRetiredPlayedAndOfflineEpisodesButDoesNotRetainAllNews() {
        val source = "https://example.invalid/media.xml"
        fun ep(n: Int) = Podcast.Episode(source, "Demo", "Episode $n", "https://example.invalid/$n.mp3", 31, n.toLong())
        val listened = ep(1); val partial = ep(2); val offline = ep(3); val untouched = ep(4); val latest = ep(5)
        Library(app).use { db ->
            db.save(Podcast(source, "Demo", listOf(listened, partial, offline, untouched), "", "Plain channel description"), false)
            db.markListened(listened, true)
            db.position(partial, 3000)
            db.save(Podcast(source, "Demo", listOf(latest)), true) { it.same(offline) }
            val current = db.load()
            assertEquals(setOf(listened.audio, partial.audio, offline.audio, latest.audio), current.feed.map { it.audio }.toSet())
            assertTrue(current.listenedTo(listened))
            assertEquals(3000, current.position(partial))
            assertEquals("Plain channel description", current.shows.getValue(source).description)
        }
    }
}
