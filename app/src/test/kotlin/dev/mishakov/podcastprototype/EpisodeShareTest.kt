// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype

import android.content.Intent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class EpisodeShareTest {
    private val source = "https://pod.example.org/feed?subscriber=private"
    private val audio = "https://audio.example.org/1.mp3"
    private val page = "https://pod.example.org/one?p=27"
    private val title = "Город — Первый"

    private fun parse(link: String, file: String = audio) = Rss.parse(source, """
        <rss version="2.0" xmlns:atom="http://www.w3.org/2005/Atom">
        <channel><title>Город</title><link>https://pod.example.org/</link>
        <item><title>Первый</title><atom:link href="https://pod.example.org/feed"/>
        <link><![CDATA[$link]]></link><enclosure type="audio/mpeg" url="$file"/></item>
        </channel></rss>""".trimIndent().toByteArray())

    private fun text(ep: Podcast.Episode) = EpisodeShare.intent(ep).getStringExtra(Intent.EXTRA_TEXT)

    @Test fun pageSurvivesReopeningAndOfflineRetention() {
        val app = RuntimeEnvironment.getApplication()
        Library(app).use { it.save(parse(page), false) }
        Library(app).use { db ->
            val old = db.load().feed.single()
            assertEquals(page, old.page)
            db.position(old, 7500)
            db.save(parse("", "https://audio.example.org/2.mp3"), true)
            val saved = db.load()
            val original = saved.feed.single { it.same(old) }
            assertEquals(7500, saved.position(original))
            assertEquals("$title\n$page", text(original))
            val share = EpisodeShare.intent(original)
            assertEquals(Intent.ACTION_SEND, share.action)
            assertEquals("text/plain", share.type)
            assertEquals("Первый", share.getStringExtra(Intent.EXTRA_SUBJECT))
            assertNull(share.data)
            assertNull(share.clipData)
            assertEquals(setOf(Intent.EXTRA_TEXT, Intent.EXTRA_SUBJECT), share.extras!!.keySet())
        }
    }

    @Test fun missingPageUsesOnlyTheEpisodeAudioAndRefreshCanSupplyAPage() {
        val old = parse("")
        assertEquals("$title\n$audio", text(old.episodes.single()))
        Library(RuntimeEnvironment.getApplication()).use { db ->
            db.save(old, false)
            db.save(parse(page), true)
            assertEquals("$title\n$page", text(db.load().feed.single()))
        }
    }

    @Test fun privateQueriesCredentialsAndLocalPathsAreNeverShared() {
        for (unsafe in listOf(source, "file:///data/secret", "content://private/audio",
                "https://user:pass@pod.example.org/1", "https://pod.local/path",
                "https://pod.example.org/?token=private", "http://pod.example.org/item",
                "https://pod.example.org/" + "x".repeat(Link.MAX_CHARS))) {
            val episode = parse(unsafe, "$audio?signature=private").episodes.single()
            assertEquals("", episode.page)
            assertEquals(title, text(episode))
        }
    }
}