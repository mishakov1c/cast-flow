// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EpisodeDescriptionTest {
    private fun episode(fields: String): Podcast.Episode {
        val source = "https://example.invalid/rss.xml"
        val xml = """
            <rss version="2.0" xmlns:content="http://purl.org/rss/1.0/modules/content/">
                <channel><title>Test</title><description>Not the episode</description><item><title>Episode</title>
                    $fields
                    <enclosure url="https://example.invalid/file.mp3" type="audio/mpeg" />
                </item></channel>
            </rss>
        """.trimIndent()
        return Rss.parse(source, xml.toByteArray()).episodes.single()
    }

    @Test fun cdataAndEscapedMarkupAreReadableAndInert() {
        val value = episode("""<description><![CDATA[<p>Hello &amp; welcome</p><script>alert(2)</script>
            <p><a href="https://example.invalid/track">Read more</a><img src="https://example.invalid/pixel">
            <br>Second line &nbsp; &#x1f642;</p>]]></description>""").description
        assertEquals("Hello & welcome\n\nRead more\nSecond line 🙂", value)
        assertFalse(value.contains("https:"))
        assertFalse(value.contains("alert"))
        assertEquals("A\n\nB", episode("<description>&lt;p&gt;A&lt;/p&gt;&lt;p&gt;B&lt;/p&gt;</description>").description)
    }

    @Test fun realNestedXmlUsesStructuralBreaksAndHidesScriptContents() {
        assertEquals("One\n\nTwo\n\n• Three", episode(
            "<description><p>One</p><script><span>hidden</span></script><p>Two</p><ul><li>Three</li></ul></description>"
        ).description)
    }

    @Test fun fullContentWinsAndEmptyFullContentFallsBack() {
        val description = "<description>Short</description>"
        assertEquals("Long", episode(description + "<content:encoded><![CDATA[<p>Long</p>]]></content:encoded>").description)
        assertEquals("Short", episode(description + "<content:encoded><![CDATA[<img src='https://example.invalid'>]]></content:encoded>").description)
        assertEquals("Plain one\n\nPlain two", episode("<description>Plain one&#10;&#10;Plain two</description>").description)
        assertEquals("", episode("").description)
    }

    @Test fun descriptionsAreBoundedWithoutCuttingEmojiInHalf() {
        val rendered = episode("<description>" + "🙂".repeat(16_000) + "</description>").description
        assertTrue(rendered.length <= EpisodeDescription.TEXT_LIMIT)
        assertTrue(rendered.endsWith("…"))
        assertFalse(rendered[rendered.lastIndex - 1].isHighSurrogate())
    }
}
