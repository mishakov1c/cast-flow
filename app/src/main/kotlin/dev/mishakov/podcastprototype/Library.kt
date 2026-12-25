// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.io.File

/** The no-backup path and existing rows match the Java prototype. */
class Library(context: Context) : SQLiteOpenHelper(
    context.applicationContext, File(context.noBackupFilesDir, "subscriptions.db").absolutePath, null, 6
) {
    class State {
        @JvmField val shows = linkedMapOf<String, Podcast>()
        @JvmField val feed = mutableListOf<Podcast.Episode>()
        val positions = linkedMapOf<Podcast.Episode, Int>()
        val listened = hashSetOf<String>()
        internal val rssAliases = linkedMapOf<String, String>()
        internal fun sourceFor(url: String): String? = url.takeIf { shows.containsKey(it) } ?: rssAliases[url]
        fun listenedTo(episode: Podcast.Episode) = episodeKey(episode) in listened
        @JvmField var last: Podcast.Episode? = null

        fun position(episode: Podcast.Episode): Int =
            positions.entries.firstOrNull { it.key.same(episode) }?.value ?: 0
    }

    override fun onConfigure(db: SQLiteDatabase) {
        db.setForeignKeyConstraintsEnabled(true)
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE podcasts(url TEXT PRIMARY KEY NOT NULL, name TEXT NOT NULL, artwork TEXT NOT NULL DEFAULT '', description TEXT NOT NULL DEFAULT '')")
        db.execSQL("CREATE TABLE episodes(channel TEXT NOT NULL REFERENCES podcasts(url) ON DELETE CASCADE," +
            " audio TEXT NOT NULL, name TEXT NOT NULL, seconds INTEGER NOT NULL, published INTEGER NOT NULL," +
            " lastMs INTEGER NOT NULL DEFAULT 0, touched INTEGER NOT NULL DEFAULT 0, description TEXT NOT NULL DEFAULT ''," +
            " listened INTEGER NOT NULL DEFAULT 0, artwork TEXT NOT NULL DEFAULT '', page TEXT NOT NULL DEFAULT '', PRIMARY KEY(channel, audio))")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        check(oldVersion in 1..5 && newVersion == 6) { "Unsupported library version" }
        if (oldVersion < 2) db.execSQL("ALTER TABLE episodes ADD COLUMN description TEXT NOT NULL DEFAULT ''")
        if (oldVersion < 3) db.execSQL("ALTER TABLE episodes ADD COLUMN listened INTEGER NOT NULL DEFAULT 0")
        if (oldVersion < 4) {
            db.execSQL("ALTER TABLE podcasts ADD COLUMN artwork TEXT NOT NULL DEFAULT ''")
            db.execSQL("ALTER TABLE episodes ADD COLUMN artwork TEXT NOT NULL DEFAULT ''")
        }
        if (oldVersion < 5) db.execSQL("ALTER TABLE podcasts ADD COLUMN description TEXT NOT NULL DEFAULT ''")
        db.execSQL("ALTER TABLE episodes ADD COLUMN page TEXT NOT NULL DEFAULT ''")
    }

    // Additive extension compatible with the previous schema-6 binaries: old clients
    // ignore this optional table; source and episode primary keys are never changed.
    override fun onOpen(db: SQLiteDatabase) {
        super.onOpen(db)
        if (!db.isReadOnly) db.execSQL("CREATE TABLE IF NOT EXISTS catalog_alias(url TEXT PRIMARY KEY NOT NULL, source TEXT NOT NULL REFERENCES podcasts(url) ON DELETE CASCADE)")
        if (!db.isReadOnly) {
            // Additive extension; triggers invalidate evidence even on older clients.
            db.execSQL("CREATE TABLE IF NOT EXISTS rss_snapshot(source TEXT PRIMARY KEY NOT NULL REFERENCES podcasts(url) ON DELETE CASCADE, identity TEXT NOT NULL, endpoint TEXT, etag TEXT, modified TEXT)")
            db.execSQL("CREATE TRIGGER IF NOT EXISTS rss_new AFTER INSERT ON podcasts BEGIN INSERT INTO rss_snapshot(source,identity) VALUES(new.url,lower(hex(randomblob(16)))); END")
            db.execSQL("INSERT OR IGNORE INTO rss_snapshot(source,identity) SELECT url,lower(hex(randomblob(16))) FROM podcasts")
            db.execSQL("CREATE TRIGGER IF NOT EXISTS rss_podcast_change AFTER UPDATE ON podcasts BEGIN UPDATE rss_snapshot SET endpoint=NULL,etag=NULL,modified=NULL WHERE source=old.url; END")
            db.execSQL("CREATE TRIGGER IF NOT EXISTS rss_episode_insert AFTER INSERT ON episodes BEGIN UPDATE rss_snapshot SET endpoint=NULL,etag=NULL,modified=NULL WHERE source=new.channel AND endpoint IS NOT NULL; END")
            db.execSQL("CREATE TRIGGER IF NOT EXISTS rss_episode_delete AFTER DELETE ON episodes BEGIN UPDATE rss_snapshot SET endpoint=NULL,etag=NULL,modified=NULL WHERE source=old.channel AND endpoint IS NOT NULL; END")
            db.execSQL("CREATE TRIGGER IF NOT EXISTS rss_episode_metadata AFTER UPDATE OF name,seconds,published,description,artwork,page,audio,channel ON episodes BEGIN UPDATE rss_snapshot SET endpoint=NULL,etag=NULL,modified=NULL WHERE (source=old.channel OR source=new.channel) AND endpoint IS NOT NULL; END")
        }
    }

    private fun sourceFor(db: SQLiteDatabase, url: String): String? {
        db.rawQuery("SELECT url FROM podcasts WHERE url=?", arrayOf(url)).use { if (it.moveToFirst()) return it.getString(0) }
        return db.rawQuery("SELECT source FROM catalog_alias WHERE url=?", arrayOf(url)).use {
            if (it.moveToFirst()) it.getString(0) else null
        }
    }

    /** Only call with a parsed public RSS and confirmed permanent redirect evidence. */
    fun rememberAlias(source: String, alias: String): Boolean {
        val db = writableDatabase
        db.beginTransaction()
        try {
            if (sourceFor(db, source) != source || sourceFor(db, alias)?.let { it != source } == true) return false
            if (source != alias) db.insertWithOnConflict("catalog_alias", null, ContentValues().apply {
                put("url", alias); put("source", source)
            }, SQLiteDatabase.CONFLICT_IGNORE)
            db.setTransactionSuccessful()
            return true
        } finally { db.endTransaction() }
    }

    fun load(): State {
        val db = readableDatabase
        val state = State()
        var latest = 0L
        db.rawQuery("SELECT url,name,artwork,description FROM podcasts ORDER BY rowid DESC", null).use { channels ->
            while (channels.moveToNext()) {
                val url = channels.getString(0)
                val title = channels.getString(1)
                val entries = mutableListOf<Podcast.Episode>()
                db.rawQuery("SELECT name,audio,seconds,published,lastMs,touched,description,listened,artwork,page FROM episodes " +
                    "WHERE channel=? ORDER BY rowid", arrayOf(url)).use { rows ->
                    while (rows.moveToNext()) {
                        val ep = Podcast.Episode(url, title, rows.getString(0), rows.getString(1),
                            rows.getInt(2), rows.getLong(3), rows.getString(6), rows.getString(8), rows.getString(9))
                        entries.add(ep)
                        val offset = rows.getInt(4)
                        if (offset > 0) state.positions[ep] = offset
                        if (rows.getInt(7) == 1) state.listened.add(episodeKey(ep))
                        val touched = rows.getLong(5)
                        if (touched > latest) {
                            latest = touched
                            state.last = ep
                        }
                    }
                }
                state.shows[url] = Podcast(url, title, entries, channels.getString(2), channels.getString(3))
                state.feed.addAll(entries)
            }
        }
        // A downgraded schema-6 client can read our existing data, and any alias
        // table exists only after this version opens the database.
        db.rawQuery("SELECT url,source FROM catalog_alias", null).use { aliases ->
            while (aliases.moveToNext()) if (state.shows.containsKey(aliases.getString(1)))
                state.rssAliases[aliases.getString(0)] = aliases.getString(1)
        }
        state.feed.sortByDescending { it.published }
        return state
    }

    internal data class RefreshSnapshot(val identity: String, val validator: FeedValidator?)

    internal fun refreshSnapshot(source: String): RefreshSnapshot? {
        val db = readableDatabase
        return db.rawQuery("SELECT identity,endpoint,etag,modified FROM rss_snapshot WHERE source=?", arrayOf(source)).use {
            if (!it.moveToFirst()) return null
            val valid = it.getString(1)?.let { endpoint ->
                FeedValidator(endpoint, it.getString(2), it.getString(3)).takeIf { value -> value.usable }
            }?.takeIf {
                db.rawQuery("SELECT 1 FROM episodes WHERE channel=? LIMIT 1", arrayOf(source)).use { rows -> rows.moveToFirst() }
            }
            RefreshSnapshot(it.getString(0), valid)
        }
    }

    /** Shared disk executor; cache evidence is committed atomically with RSS rows. */
    internal fun commitRefresh(source: String, before: RefreshSnapshot, read: FeedRead,
                               keepOffline: (Podcast.Episode) -> Boolean): RefreshOutcome? {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val current = refreshSnapshot(source) ?: return RefreshOutcome.FAILED
            if (current.identity != before.identity) return RefreshOutcome.FAILED
            val show = read.show
            if (show == null) {
                if (before.validator == null || current.validator != before.validator) return null
                db.setTransactionSuccessful()
                return RefreshOutcome.UNCHANGED
            }
            if (show.source != source) return RefreshOutcome.FAILED
            save(show, true, keepOffline)
            val fields = ContentValues().apply {
                put("endpoint", read.validator?.endpoint)
                put("etag", read.validator?.etag)
                put("modified", read.validator?.modified)
            }
            check(db.update("rss_snapshot", fields, "source=? AND identity=?", arrayOf(source, before.identity)) == 1)
            db.setTransactionSuccessful()
            return RefreshOutcome.UPDATED
        } finally { db.endTransaction() }
    }

    private data class Previous(val position: Long, val touched: Long, val episode: Podcast.Episode, val listened: Int)

    @Throws(Problem::class)
    @JvmOverloads
    fun save(show: Podcast, refresh: Boolean, keepOffline: (Podcast.Episode) -> Boolean = { false }) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val previous = mutableMapOf<String, Previous>()
            val where = arrayOf(show.source)
            db.rawQuery("SELECT audio,lastMs,touched,description,name,seconds,published,listened,artwork,page FROM episodes WHERE channel=? ORDER BY rowid", where).use { c ->
                while (c.moveToNext()) {
                    val episode = Podcast.Episode(show.source, show.title, c.getString(4), c.getString(0),
                        c.getInt(5), c.getLong(6), c.getString(3), c.getString(8), c.getString(9))
                    previous[episode.audio] = Previous(c.getLong(1), c.getLong(2), episode, c.getInt(7))
                }
            }
            val exists = db.rawQuery("SELECT 1 FROM podcasts WHERE url=?", where).use { it.moveToFirst() }
            if (!refresh && (exists || sourceFor(db, show.source) != null ||
                    show.confirmedRssAlias?.let { sourceFor(db, it) != null } == true)) throw Problem(Problem.DUPLICATE)
            if (!exists && refresh) throw Problem("Подписка больше не доступна.")
            if (show.episodes.isEmpty()) throw Problem(Problem.EMPTY)
            val row = ContentValues().apply {
                put("name", show.title)
                put("artwork", Link.artworkOrEmpty(show.artwork))
                if (!refresh || show.description.isNotBlank()) put("description", show.description.take(12_000))
            }
            if (refresh) {
                db.update("podcasts", row, "url=?", where)
                db.delete("episodes", "channel=?", where)
            } else {
                row.put("url", show.source)
                db.insertOrThrow("podcasts", null, row)
            }
            val newAudio = show.episodes.mapTo(hashSetOf()) { it.audio }
            val retained = if (refresh) previous.values.filter {
                it.episode.audio !in newAudio &&
                    (it.position > 0 || it.touched > 0 || it.listened != 0 || keepOffline(it.episode))
            }.map { it.episode } else emptyList()
            for (episode in show.episodes + retained) {
                row.clear()
                row.put("channel", show.source)
                row.put("name", episode.title)
                row.put("published", episode.published)
                row.put("seconds", episode.seconds)
                row.put("audio", episode.audio)
                val old = previous[episode.audio]
                if (old != null) {
                    row.put("lastMs", old.position)
                    row.put("touched", old.touched)
                    row.put("listened", old.listened)
                }
                val description = episode.description.ifEmpty { old?.episode?.description.orEmpty() }
                row.put("description", description)
                row.put("artwork", Link.artworkOrEmpty(episode.artwork))
                row.put("page", EpisodeShare.publicLink(episode.page))
                db.insertOrThrow("episodes", null, row)
            }
            show.confirmedRssAlias?.let { alias ->
                // A refresh must not rewrite identities or join previously separate subscriptions.
                if (sourceFor(db, alias)?.let { it == show.source } != false)
                    db.insertWithOnConflict("catalog_alias", null, ContentValues().apply {
                        put("url", alias); put("source", show.source)
                    }, SQLiteDatabase.CONFLICT_IGNORE)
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

    fun markListened(episode: Podcast.Episode, value: Boolean): Boolean {
        val fields = ContentValues().apply { put("listened", if (value) 1 else 0) }
        return writableDatabase.update("episodes", fields, "channel=? AND audio=?",
            arrayOf(episode.source, episode.audio)) == 1
    }

    fun remove(source: String) {
        writableDatabase.delete("podcasts", "url=?", arrayOf(source))
    }
}
