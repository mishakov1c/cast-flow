// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype

import android.content.Context
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.net.HttpURLConnection

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CatalogAliasTest {
    private val context get() = RuntimeEnvironment.getApplication() as Context
    private val old = "https://old.example.com/podcast.xml"
    private val next = "https://new.example.com/feed.xml"
    private val audio = "https://media.example.com/example.wav"
    private fun show(url: String) = Podcast(url,"Одинаковое название",listOf(Podcast.Episode(url,"Одинаковое название","Выпуск",audio,10,1)), "")
    private fun transport(status: Int) = Transport(Transport.Connector { url ->
        object : HttpURLConnection(url) {
            override fun getResponseCode() = if (url.toString() == old) status else 200
            override fun getHeaderField(name: String?) = if (name == "Location") next else null
            override fun getContentType() = "application/rss+xml"
            override fun getInputStream() = ByteArrayInputStream("""<rss version="2.0"><channel><title>Одинаковое название</title><item><title>Выпуск</title><enclosure url="$audio" type="audio/wav" length="100"/></item></channel></rss>""".toByteArray())
            override fun connect() = Unit
            override fun disconnect() = Unit
            override fun usingProxy() = false
        }
    })
    @Test fun permanentRedirectKeepsCanonicalSourceAndEpisodeKey() {
        val previous = show(old)
        val refreshed = transport(301).feed(old)
        assertEquals(old, refreshed.source); assertEquals(next, refreshed.confirmedRssAlias)
        Library(context).use { db ->
            db.save(previous,false); db.position(previous.episodes[0],4200); db.markListened(previous.episodes[0],true)
            db.save(refreshed,true)
            val state = db.load(); assertEquals(old,state.sourceFor(next)); assertEquals(1,state.shows.size)
            assertEquals(episodeKey(previous.episodes[0]),episodeKey(state.feed.single()))
            assertEquals(4200,state.position(state.feed.single())); assertTrue(state.listenedTo(state.feed.single()))
            assertThrows(Problem::class.java) { db.save(show(next),false) }
            assertEquals(1,db.load().shows.size)
        }
    }
    @Test fun temporaryRedirectDoesNotCreateAliasAndDistinctTitleRemainsDistinct() {
        val refreshed = transport(302).feed(old)
        assertNull(refreshed.confirmedRssAlias)
        Library(context).use { db ->
            db.save(refreshed,false); assertNull(db.load().sourceFor(next))
            db.save(show(next),false)
            assertEquals(2,db.load().shows.size)
        }
    }
    @Test fun confirmedAliasPersistsAndCannotHijackExistingPrimaryKey() {
        Library(context).use { db ->
            db.save(show(old),false); assertTrue(db.rememberAlias(old,next)); assertEquals(old,db.load().sourceFor(next))
            assertFalse(db.rememberAlias("https://unsubscribed.example.com/rss",next))
        }
        Library(context).use { db ->
            assertEquals(old,db.load().sourceFor(next)); db.remove(old); assertNull(db.load().sourceFor(next))
            db.save(show(next),false); db.save(show(old),false)
            assertFalse(db.rememberAlias(old,next)); assertEquals(next,db.load().sourceFor(next))
        }
    }
    @Test fun oldSchemaSixReopensWithoutRewritingRowsAndQueriesRemainDistinct() {
        val query = "$old?token=1"
        val other = "$old?token=2"
        Library(context).use { db ->
            db.save(show(query),false); db.position(show(query).episodes[0],1234)
            db.writableDatabase.execSQL("DROP TABLE catalog_alias")
        }
        Library(context).use { db ->
            assertEquals(6,db.readableDatabase.version); assertNull(db.load().sourceFor(other))
            assertEquals(1234,db.load().position(show(query).episodes[0])); db.save(show(other),false)
            assertEquals(setOf(query,other),db.load().shows.keys)
        }
    }
}