// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype

import android.app.Application
import android.database.sqlite.SQLiteConstraintException
import android.database.sqlite.SQLiteDatabase
import java.io.File
import org.junit.Assert.assertEquals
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
            db.save(Rss.parse(Samples.FEED, Samples.rss().toByteArray()), true)
        }
        Library(app).use { db ->
            val after = db.load()
            assertEquals(1, db.readableDatabase.version)
            assertEquals("Студия & тест", after.shows.getValue(Samples.FEED).title)
            assertEquals(Samples.TRACK, after.last?.audio)
            assertEquals(45_000, after.position(checkNotNull(after.last)))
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
}
