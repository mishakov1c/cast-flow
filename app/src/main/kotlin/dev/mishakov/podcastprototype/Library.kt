// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteConstraintException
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
        internal fun canonical(episode: Podcast.Episode): Podcast.Episode? = feed.firstOrNull { it.same(episode) }
        internal fun canonicalKey(episode: Podcast.Episode) = episodeKey(canonical(episode) ?: episode)
        fun listenedTo(episode: Podcast.Episode) = canonicalKey(episode) in listened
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
            // Optional schema-6 extension. Anchor rows keep their original PK and file hash;
            // aliases are physical legacy rows, not deleted/rekeyed files. Both foreign keys
            // clear stale mapping when a pre-identity client replaces RSS rows.
            db.beginTransaction()
            try {
                db.execSQL("CREATE TABLE IF NOT EXISTS episode_identity(channel TEXT NOT NULL, anchor TEXT NOT NULL, canonical TEXT NOT NULL, guid TEXT NOT NULL DEFAULT '', latest TEXT NOT NULL, PRIMARY KEY(channel,anchor), FOREIGN KEY(channel,anchor) REFERENCES episodes(channel,audio) ON DELETE CASCADE, FOREIGN KEY(channel,canonical) REFERENCES episodes(channel,audio) ON DELETE CASCADE)")
                db.execSQL("CREATE INDEX IF NOT EXISTS episode_identity_canonical ON episode_identity(channel,canonical)")
                // Only subscription-scoped hashes and the latest publication date, no audio or URLs.
                db.execSQL("CREATE TABLE IF NOT EXISTS rss_seen_episode(channel TEXT NOT NULL REFERENCES podcasts(url) ON DELETE CASCADE, token TEXT NOT NULL, PRIMARY KEY(channel,token))")
                db.execSQL("CREATE TABLE IF NOT EXISTS rss_notice_state(channel TEXT PRIMARY KEY NOT NULL REFERENCES podcasts(url) ON DELETE CASCADE, latest INTEGER NOT NULL)")
                // New/legacy rows need one full response to learn GUIDs. A feed with no GUID
                // still gets a durable sidecar row, so this never disables later valid 304s.
                db.execSQL("UPDATE rss_snapshot SET endpoint=NULL,etag=NULL,modified=NULL WHERE source IN (SELECT DISTINCT e.channel FROM episodes e LEFT JOIN episode_identity i ON i.channel=e.channel AND i.anchor=e.audio WHERE i.anchor IS NULL)")
                db.execSQL("INSERT OR IGNORE INTO episode_identity(channel,anchor,canonical,latest) SELECT channel,audio,audio,audio FROM episodes")
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }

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
                val stored = stored(db, url, title)
                val anchors = stored.mapTo(hashSetOf()) { it.episode.storageAudio }
                val groups = stored.groupBy { if (it.canonical in anchors) it.canonical else it.episode.storageAudio }
                for ((canonical, members) in groups) {
                    val old = members.first { it.episode.storageAudio == canonical }
                    val value = old.episode
                    val ep = Podcast.Episode(url, title, value.title, value.audio, value.seconds,
                        value.published, value.description, value.artwork, value.page, value.guid,
                        canonical, members.map { it.episode.storageAudio }.filter { it != canonical })
                    entries.add(ep)
                    if (old.position > 0) state.positions[ep] = old.position.toInt()
                    if (old.listened == 1) state.listened.add(episodeKey(ep))
                    if (old.touched > latest) {
                        latest = old.touched
                        state.last = ep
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
                db.rawQuery("SELECT 1 FROM episodes WHERE channel=? LIMIT 1", arrayOf(source)).use { rows -> rows.moveToFirst() } &&
                    db.rawQuery("SELECT 1 FROM episodes e LEFT JOIN episode_identity i ON i.channel=e.channel AND i.anchor=e.audio WHERE e.channel=? AND i.anchor IS NULL LIMIT 1", arrayOf(source)).use { !it.moveToFirst() }
            }
            RefreshSnapshot(it.getString(0), valid)
        }
    }

    /** Shared disk executor; cache evidence is committed atomically with RSS rows. */
    internal fun commitRefresh(source: String, before: RefreshSnapshot, read: FeedRead,
                               keepOffline: (Podcast.Episode) -> Boolean): RefreshOutcome? =
        commitRefreshDetailed(source, before, read, keepOffline)?.outcome

    internal fun commitRefreshDetailed(source: String, before: RefreshSnapshot, read: FeedRead,
                                      keepOffline: (Podcast.Episode) -> Boolean): FeedCommit? {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val current = refreshSnapshot(source) ?: return FeedCommit(RefreshOutcome.FAILED)
            if (current.identity != before.identity) return FeedCommit(RefreshOutcome.FAILED)
            val show = read.show
            if (show == null) {
                if (before.validator == null || current.validator != before.validator) return null
                db.setTransactionSuccessful()
                return FeedCommit(RefreshOutcome.UNCHANGED)
            }
            if (show.source != source) return FeedCommit(RefreshOutcome.FAILED)
            val newEpisodes = saveWithHistory(show, true, keepOffline)
            val fields = ContentValues().apply {
                put("endpoint", read.validator?.endpoint)
                put("etag", read.validator?.etag)
                put("modified", read.validator?.modified)
            }
            check(db.update("rss_snapshot", fields, "source=? AND identity=?", arrayOf(source, before.identity)) == 1)
            db.setTransactionSuccessful()
            return FeedCommit(RefreshOutcome.UPDATED, newEpisodes)
        } finally { db.endTransaction() }
    }

    private fun stored(db: SQLiteDatabase, source: String, title: String): List<EpisodeIdentity.Stored> =
        db.rawQuery("SELECT e.audio,e.lastMs,e.touched,e.description,e.name,e.seconds,e.published,e.listened,e.artwork,e.page,i.guid,i.latest,i.canonical FROM episodes e LEFT JOIN episode_identity i ON i.channel=e.channel AND i.anchor=e.audio WHERE e.channel=? ORDER BY e.rowid", arrayOf(source)).use { c ->
            buildList {
                while (c.moveToNext()) {
                    val anchor = c.getString(0)
                    val ep = Podcast.Episode(source, title, c.getString(4), c.getString(11) ?: anchor,
                        c.getInt(5), c.getLong(6), c.getString(3), c.getString(8), c.getString(9),
                        c.getString(10).orEmpty(), anchor)
                    add(EpisodeIdentity.Stored(ep, c.getString(12) ?: anchor, c.getLong(1), c.getLong(2), c.getInt(7)))
                }
            }
        }

    @Throws(Problem::class)
    @JvmOverloads
    fun save(show: Podcast, refresh: Boolean, keepOffline: (Podcast.Episode) -> Boolean = { false }) {
        saveWithHistory(show, refresh, keepOffline)
    }

    private fun noticeKey(ep: Podcast.Episode): String =
        episodeKey(ep.source, if (ep.guid.isNotEmpty()) "guid:" + ep.guid else "anchor:" + ep.storageAudio)

    /** Compare canonical identities, not titles or enclosure URLs. Keep hashes even when RSS rotates
     * older unplayed items out of the local library; unsubscribe cascades the history. */
    private fun saveWithHistory(show: Podcast, refresh: Boolean,
                                keepOffline: (Podcast.Episode) -> Boolean): List<Podcast.Episode> {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val where = arrayOf(show.source)
            val previous = stored(db, show.source, show.title)
            val exists = db.rawQuery("SELECT 1 FROM podcasts WHERE url=?", where).use { it.moveToFirst() }
            if (!refresh && (exists || sourceFor(db, show.source) != null ||
                    show.confirmedRssAlias?.let { sourceFor(db, it) != null } == true)) throw Problem(Problem.DUPLICATE)
            if (!exists && refresh) throw Problem("Подписка больше не доступна.")
            if (show.episodes.isEmpty()) throw Problem(Problem.EMPTY)
            // The RSS parser already filters repeated no-GUID enclosures. A caller bypassing
            // the parser must not turn an invalid replacement into a successful partial write.
            val legacy = show.episodes.filter { it.guid.isEmpty() }.map { it.audio }
            if (legacy.size != legacy.toSet().size) throw SQLiteConstraintException("Duplicate episode enclosure")
            val resolved = EpisodeIdentity.resolve(show.source, show.episodes, previous, keepOffline)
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
            fun putEpisode(episode: Podcast.Episode, anchor: String, position: Long, touched: Long, listened: Int) {
                row.clear()
                row.put("channel", show.source)
                row.put("name", episode.title)
                row.put("published", episode.published)
                row.put("seconds", episode.seconds)
                row.put("audio", anchor)
                row.put("lastMs", position)
                row.put("touched", touched)
                row.put("listened", listened)
                row.put("description", episode.description)
                row.put("artwork", Link.artworkOrEmpty(episode.artwork))
                row.put("page", EpisodeShare.publicLink(episode.page))
                db.insertOrThrow("episodes", null, row)
            }
            for (item in resolved) {
                putEpisode(item.episode, item.anchor, item.position, item.touched, item.listened)
                // Preserve the original alias rows (including independent historical positions).
                // A legacy binary can still see both copies; the new UI shows the canonical item.
                for (alias in item.aliases) putEpisode(alias.episode, alias.episode.storageAudio,
                    alias.position, alias.touched, alias.listened)
            }
            for (item in resolved) {
                for (anchor in listOf(item.anchor) + item.aliases.map { it.episode.storageAudio }) {
                    db.insertOrThrow("episode_identity", null, ContentValues().apply {
                        put("channel", show.source); put("anchor", anchor); put("canonical", item.anchor)
                        put("guid", item.episode.guid); put("latest", item.episode.audio)
                    })
                }
            }
            // Seed the previous library on upgrade and seed new subscriptions without alerting.
            fun remember(ep: Podcast.Episode): Boolean =
                db.insertWithOnConflict("rss_seen_episode", null, ContentValues().apply {
                    put("channel", show.source); put("token", noticeKey(ep))
                }, SQLiteDatabase.CONFLICT_IGNORE) != -1L
            previous.forEach { remember(it.episode) }
            val last = db.rawQuery("SELECT latest FROM rss_notice_state WHERE channel=?", where)
                .use { if (it.moveToFirst()) it.getLong(0) else 0L }
            val watermark = maxOf(last, previous.maxOfOrNull { it.episode.published } ?: 0L)
            val anchors = previous.mapTo(hashSetOf()) { it.episode.storageAudio }
            val fresh = mutableListOf<Podcast.Episode>()
            for (item in resolved) {
                val ep = item.episode
                val unseen = remember(ep)
                if (refresh && previous.isNotEmpty() && unseen && item.anchor !in anchors &&
                    (ep.published == 0L || ep.published >= watermark)) fresh.add(ep)
            }
            db.insertWithOnConflict("rss_notice_state", null, ContentValues().apply {
                put("channel", show.source)
                put("latest", maxOf(watermark, resolved.maxOfOrNull { it.episode.published } ?: 0L))
            }, SQLiteDatabase.CONFLICT_REPLACE)
            show.confirmedRssAlias?.let { alias ->
                // A refresh must not rewrite identities or join previously separate subscriptions.
                if (sourceFor(db, alias)?.let { it == show.source } != false)
                    db.insertWithOnConflict("catalog_alias", null, ContentValues().apply {
                        put("url", alias); put("source", show.source)
                    }, SQLiteDatabase.CONFLICT_IGNORE)
            }
            db.setTransactionSuccessful()
            return fresh
        } finally {
            db.endTransaction()
        }
    }

    private fun canonicalAnchor(db: SQLiteDatabase, episode: Podcast.Episode): String =
        db.rawQuery("SELECT canonical FROM episode_identity WHERE channel=? AND anchor=?",
            arrayOf(episode.source, episode.storageAudio)).use {
            if (it.moveToFirst()) it.getString(0) else episode.storageAudio
        }

    fun position(episode: Podcast.Episode, positionMs: Int) {
        val values = ContentValues().apply {
            put("lastMs", positionMs.coerceAtLeast(0))
            put("touched", System.currentTimeMillis())
        }
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.update("episodes", values, "channel=? AND audio=?", arrayOf(episode.source, canonicalAnchor(db, episode)))
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    fun markListened(episode: Podcast.Episode, value: Boolean): Boolean {
        val fields = ContentValues().apply { put("listened", if (value) 1 else 0) }
        val db = writableDatabase
        db.beginTransaction()
        try {
            val canonical = canonicalAnchor(db, episode)
            val changed = db.update("episodes", fields,
                "channel=? AND (audio=? OR audio IN (SELECT anchor FROM episode_identity WHERE channel=? AND canonical=?))",
                arrayOf(episode.source, canonical, episode.source, canonical))
            db.setTransactionSuccessful()
            return changed > 0
        } finally { db.endTransaction() }
    }

    fun remove(source: String) {
        writableDatabase.delete("podcasts", "url=?", arrayOf(source))
    }
}
