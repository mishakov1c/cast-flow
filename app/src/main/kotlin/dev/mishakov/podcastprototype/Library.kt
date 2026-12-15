// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.io.File

/** Version 1 and the no-backup path intentionally match the Java prototype. */
class Library(context: Context) : SQLiteOpenHelper(
    context.applicationContext, File(context.noBackupFilesDir, "subscriptions.db").absolutePath, null, 1
) {
    class State {
        @JvmField val shows = linkedMapOf<String, Podcast>()
        @JvmField val feed = mutableListOf<Podcast.Episode>()
        val positions = linkedMapOf<Podcast.Episode, Int>()
        @JvmField var last: Podcast.Episode? = null

        fun position(episode: Podcast.Episode): Int =
            positions.entries.firstOrNull { it.key.same(episode) }?.value ?: 0
    }

    override fun onConfigure(db: SQLiteDatabase) {
        db.setForeignKeyConstraintsEnabled(true)
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE podcasts(url TEXT PRIMARY KEY NOT NULL, name TEXT NOT NULL)")
        db.execSQL("CREATE TABLE episodes(channel TEXT NOT NULL REFERENCES podcasts(url) ON DELETE CASCADE," +
            " audio TEXT NOT NULL, name TEXT NOT NULL, seconds INTEGER NOT NULL, published INTEGER NOT NULL," +
            " lastMs INTEGER NOT NULL DEFAULT 0, touched INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(channel, audio))")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        error("Unsupported library version")
    }

    fun load(): State {
        val db = readableDatabase
        val state = State()
        var latest = 0L
        db.rawQuery("SELECT url,name FROM podcasts ORDER BY rowid DESC", null).use { channels ->
            while (channels.moveToNext()) {
                val url = channels.getString(0)
                val title = channels.getString(1)
                val entries = mutableListOf<Podcast.Episode>()
                db.rawQuery("SELECT name,audio,seconds,published,lastMs,touched FROM episodes " +
                    "WHERE channel=? ORDER BY rowid", arrayOf(url)).use { rows ->
                    while (rows.moveToNext()) {
                        val ep = Podcast.Episode(url, title, rows.getString(0), rows.getString(1),
                            rows.getInt(2), rows.getLong(3))
                        entries.add(ep)
                        val offset = rows.getInt(4)
                        if (offset > 0) state.positions[ep] = offset
                        val touched = rows.getLong(5)
                        if (touched > latest) {
                            latest = touched
                            state.last = ep
                        }
                    }
                }
                state.shows[url] = Podcast(url, title, entries)
                state.feed.addAll(entries)
            }
        }
        state.feed.sortByDescending { it.published }
        return state
    }

    @Throws(Problem::class)
    fun save(show: Podcast, refresh: Boolean) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val previous = mutableMapOf<String, Pair<Long, Long>>()
            val where = arrayOf(show.source)
            db.rawQuery("SELECT audio,lastMs,touched FROM episodes WHERE channel=?", where).use { c ->
                while (c.moveToNext()) previous[c.getString(0)] = c.getLong(1) to c.getLong(2)
            }
            if (previous.isNotEmpty() && !refresh) throw Problem(Problem.DUPLICATE)
            if (previous.isEmpty() && refresh) throw Problem("Подписка больше не доступна.")
            if (show.episodes.isEmpty()) throw Problem(Problem.EMPTY)
            val row = ContentValues().apply { put("name", show.title) }
            if (refresh) {
                db.update("podcasts", row, "url=?", where)
                db.delete("episodes", "channel=?", where)
            } else {
                row.put("url", show.source)
                db.insertOrThrow("podcasts", null, row)
            }
            for (episode in show.episodes) {
                row.clear()
                row.put("channel", show.source)
                row.put("name", episode.title)
                row.put("published", episode.published)
                row.put("seconds", episode.seconds)
                row.put("audio", episode.audio)
                previous[episode.audio]?.let { (position, touched) ->
                    row.put("lastMs", position)
                    row.put("touched", touched)
                }
                db.insertOrThrow("episodes", null, row)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun position(episode: Podcast.Episode, positionMs: Int) {
        val values = ContentValues().apply {
            put("lastMs", positionMs.coerceAtLeast(0))
            put("touched", System.currentTimeMillis())
        }
        writableDatabase.update("episodes", values, "channel=? AND audio=?", arrayOf(episode.source, episode.audio))
    }

    fun remove(source: String) {
        writableDatabase.delete("podcasts", "url=?", arrayOf(source))
    }
}
