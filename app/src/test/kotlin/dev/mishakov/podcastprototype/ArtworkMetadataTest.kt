// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype

import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ArtworkMetadataTest {
    private val cover = "https://images.example.org/episode.png"
    private val show = "https://images.example.org/show.jpg"

    @Test fun rssChoosesScopedItunesMediaAndShowFallbackWithoutFetching() {
        val content = Samples.SONG.replace("</item>", """
            <media:group><media:thumbnail url="https://images.example.org/alternate.png"/></media:group>
            <description><![CDATA[<img src="https://images.example.org/ignored.png"/>]]></description>
            <itunes:image href="http://images.example.org/unsafe.jpg"/>
            <itunes:image href="$cover?width=512&amp;quality=95"/>
            <itunes:image href="https://images.example.org/also-ignored.jpg"/>
            </item>
        """.trimIndent())
        val mediaOnly = Samples.SONG.replace("1.mp3", "2.mp3").replace("</item>",
            """<media:group><media:thumbnail url="$cover"/></media:group></item>""")
        val noArt = Samples.SONG.replace("1.mp3", "3.mp3").replace("</item>",
            """<ignored><itunes:image href="$cover"/></ignored><fake:image xmlns:fake="https://example.org" href="$cover"/></item>""")
        val xml = Samples.rss("""<image><url>https://images.example.org/channel.png</url></image>
            <itunes:image href="$show"/>$content$mediaOnly$noArt""")
            .replace("version='2.0'", "version='2.0' xmlns:media='http://search.yahoo.com/mrss/'")
        val hits = AtomicInteger()
        val t = Transport { url ->
            assertEquals(Samples.FEED, url.toString())
            hits.incrementAndGet()
            Samples.Connection(url, xml)
        }
        val parsed = t.feed(Samples.FEED)
        assertEquals(show, parsed.artwork)
        assertEquals(listOf("$cover?width=512&quality=95", cover, ""), parsed.episodes.map { it.artwork })
        assertEquals(1, hits.get())
        val standard = Rss.parse(Samples.FEED, Samples.rss("<image><url>$show</url></image>" + Samples.SONG).toByteArray())
        assertEquals(show, standard.artwork)
        assertEquals("", standard.episodes.single().artwork)
    }

    @Test fun invalidMetadataIsOmittedAndDoesNotLoseTheEpisode() {
        for (url in listOf("http://images.example.org/clear.png", "data:image/png;base64,x",
            "https://localhost/private.png", "https://user:secret@images.example.org/private.png",
            "https://images.example.org:444/art.png", "https://[::1]/image.png",
            "https://100.64.0.1/image.png", "https://images.local/img", "https://images.example.org/" + "x".repeat(4_096))) {
            val item = Samples.SONG.replace("</item>", """<itunes:image href="$url"/></item>""")
            val result = Rss.parse(Samples.FEED, Samples.rss(item).toByteArray())
            assertEquals("", result.episodes.single().artwork)
            assertEquals(Samples.TRACK, result.episodes.single().audio)
        }
    }

    @Test fun boundedImageTransportChecksEachHopAndDoesNotForwardOrigin() {
        val hops = mutableListOf<Samples.Connection>()
        val image = byteArrayOf(1, 2, 3, 4)
        val t = Transport { url ->
            val first = hops.isEmpty()
            object : Samples.Connection(url, "") {
                override fun getResponseCode(): Int {
                    assertFalse(instanceFollowRedirects)
                    assertEquals("identity", getRequestProperty("Accept-Encoding"))
                    assertTrue(getRequestProperty("Accept").startsWith("image/jpeg"))
                    assertNull(getRequestProperty("Authorization"))
                    assertNull(getRequestProperty("Referer"))
                    assertNull(getRequestProperty("Cookie"))
                    assertNull(getRequestProperty("Range"))
                    assertEquals(if (first) "$cover?key=demo" else "https://cdn.example.org/show.png", url.toString())
                    return if (first) 302 else 200
                }
            }.apply {
                location = "https://cdn.example.org/show.png"
                mime = "image/png"
                response = image
            }.also(hops::add)
        }
        assertArrayEquals(image, t.artwork("$cover?key=demo"))
        assertEquals(2, hops.size)
        assertTrue(hops.all { it.closed })
        for (location in listOf("http://images.example.org/a.png", "file:///private",
            "https://images.local/blocked", "https://images.example.org:4433/blocked", cover)) {
            val hits = AtomicInteger()
            val result = Transport { url ->
                hits.incrementAndGet()
                Samples.Connection(url, "").apply { status = 307; this.location = location }
            }
            assertThrows(IOException::class.java) { result.artwork(cover) }
            assertEquals(if (location == cover) 4 else 1, hits.get())
        }
    }

    @Test fun transportRejectsNonImagesAndBothAdvertisedAndHiddenOversizeBodies() {
        for (type in listOf("image/svg+xml", "text/html", "application/xml", "audio/mp4")) {
            val t = Transport { Samples.Connection(it, "not image").apply { mime = type } }
            assertThrows(IOException::class.java) { t.artwork(cover) }
        }
        for (declared in listOf(-1L, MAX_ARTWORK_BYTES.toLong() + 1)) {
            val t = Transport {
                object : Samples.Connection(it, "") {
                    override fun getContentLengthLong() = declared
                }.apply { mime = "image/png"; response = ByteArray(MAX_ARTWORK_BYTES + 1) }
            }
            assertThrows(IOException::class.java) { t.artwork(cover) }
        }
        val compressed = Transport { Samples.Connection(it, "compressed").apply { mime = "image/png"; encoding = "gzip" } }
        assertThrows(IOException::class.java) { compressed.artwork(cover) }
    }
}
