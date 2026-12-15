// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype

import org.junit.Assert.*
import org.junit.Test

class OpmlTest {
    private fun read(xml: String) = Opml.parse(xml.byteInputStream())
    private fun doc(rows: String) = """<opml version="2.0"><head/><body>$rows</body></opml>"""
    private fun item(url: String) = """<outline type="rss" text="Test" xmlUrl="$url"/>"""

    @Test fun nestedImportDedupAndLocalPreviewCounts() {
        val url = "https://feed.example/rss?k=x&amp;a=y"
        val parsed = read(doc("<outline text='Folder'>" + item(url) +
            item("HTTPS://FEED.EXAMPLE:443/rss?k=x&amp;a=y#ignore") +
            item("http://feed.example/old") +
            "<outline type='include' url='https://example.invalid/more.opml'>" +
            item("https://example.invalid/hidden") + "</outline></outline>"))
        assertEquals(1, parsed.duplicates)
        assertEquals(1, parsed.skipped)
        assertEquals("https://feed.example/rss?k=x&a=y", parsed.feeds.single().url)
        assertEquals(1, Opml.preview(parsed, listOf(parsed.feeds.single().url)).existing)
        assertEquals("feed.example", Opml.safeLocation(parsed.feeds.single().url))
        assertEquals("feed.example", Opml.safeTitleForPreview(Opml.Feed(parsed.feeds.single().url, "https://feed.example/?private")))
    }

    @Test fun exportRoundTripsUtf8Utf16AndEscapesSpecialCharacters() {
        val feed = Opml.Feed("https://feed.example/rss?k=x&a=y", "Тест < & \"")
        val result = Opml.export(listOf(feed))
        assertEquals(feed, Opml.parse(result.inputStream()).feeds.single())
        val alternate = String(result, Charsets.UTF_8).replace("UTF-8", "UTF-16")
        assertEquals(feed, Opml.parse((byteArrayOf(-1, -2) + alternate.toByteArray(Charsets.UTF_16LE)).inputStream()).feeds.single())
        assertEquals(feed, Opml.parse((byteArrayOf(-17, -69, -65) + result).inputStream()).feeds.single())
    }

    @Test fun rejectExternalEntitiesBeforeAnyResolution() {
        assertThrows(IllegalArgumentException::class.java) {
            read("<!DOCTYPE opml SYSTEM 'https://example.invalid/external'>" + doc(""))
        }
        assertThrows(IllegalArgumentException::class.java) {
            read("<!DOCTYPE opml [<!ENTITY x SYSTEM 'file:///secret'>]>" + doc("&x;"))
        }
    }

    @Test fun rejectMalformedOversizeAndExcessiveNesting() {
        assertThrows(Exception::class.java) { read("<opml version='2.0'><body>") }
        assertThrows(IllegalArgumentException::class.java) {
            Opml.parse(ByteArray(Opml.MAX_BYTES + 1).inputStream())
        }
        assertThrows(Exception::class.java) { read(doc("<outline>".repeat(33) + "</outline>".repeat(33))) }
        assertThrows(Exception::class.java) { read(doc(item("https://feed.example/").repeat(Opml.MAX_FEEDS + 1))) }
    }

    @Test fun emptyIsSafeAndOtherOutlineTypesAreNotFollowed() {
        assertTrue(read(doc("")).feeds.isEmpty())
        assertTrue(read(doc("<outline type='link' xmlUrl='https://feed.example/'/>")).feeds.isEmpty())
        assertTrue(read(doc(item("https://user:pass@feed.example/rss"))).feeds.isEmpty())
    }
}
