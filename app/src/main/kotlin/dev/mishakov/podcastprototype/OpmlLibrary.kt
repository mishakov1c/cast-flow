// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase

internal fun Library.opmlSubscriptions(): List<Opml.Feed> {
    return readableDatabase.rawQuery("SELECT url,name FROM podcasts ORDER BY rowid", null).use { rows ->
        buildList { while (rows.moveToNext()) add(Opml.Feed(rows.getString(0), rows.getString(1))) }
    }
}

internal fun Library.addOpmlSubscriptions(feeds: List<Opml.Feed>): Int {
    require(feeds.size <= Opml.MAX_FEEDS)
    val db = writableDatabase
    db.beginTransaction()
    try {
        val current = opmlSubscriptions().map { it.url }
        val additions = Opml.preview(Opml.Parsed(feeds, 0, 0), current).additions
        var inserted = 0
        for (feed in additions) {
            val row = ContentValues().apply {
                put("url", Link.https(feed.url))
                put("name", feed.title.take(220))
            }
            if (db.insertWithOnConflict("podcasts", null, row, SQLiteDatabase.CONFLICT_IGNORE) != -1L) inserted++
        }
        db.setTransactionSuccessful()
        return inserted
    } finally { db.endTransaction() }
}
