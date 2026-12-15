// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.StringReader
import java.net.URI
import java.nio.ByteBuffer
import java.util.Locale
import javax.xml.parsers.SAXParserFactory
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.SAXParseException
import org.xml.sax.helpers.DefaultHandler

internal object Opml {
    const val MAX_BYTES = 1024 * 1024
    const val MAX_FEEDS = 1000
    private val forbidden = Regex("<!\\s*(?:DOCTYPE|ENTITY)\\b", RegexOption.IGNORE_CASE)
    private val declaration = Regex("""^\s*<\?xml\s[^?]*\bencoding\s*=\s*(['"])([A-Za-z0-9_-]+)\1""", RegexOption.IGNORE_CASE)
    private val unsafe = Regex("[\\p{Cc}\\u202A-\\u202E\\u2066-\\u2069]")
    data class Feed(val url: String, val title: String)
    data class Parsed(val feeds: List<Feed>, val duplicates: Int, val skipped: Int)
    data class Preview(val additions: List<Feed>, val existing: Int, val duplicates: Int, val skipped: Int)

    fun parse(input: InputStream): Parsed {
        val buffer = ByteArray(8192)
        val data = ByteArrayOutputStream()
        while (true) {
            val count = input.read(buffer, 0, minOf(buffer.size, MAX_BYTES + 1 - data.size()))
            if (count < 0) break
            if (count == 0) {
                val single = input.read()
                if (single < 0) break
                data.write(single)
            } else data.write(buffer, 0, count)
            require(data.size() <= MAX_BYTES) { "Файл OPML больше 1 МБ." }
        }
        val bytes = data.toByteArray()
        val prefix = bytes.take(3).map { it.toInt() and 255 }
        val (charset, offset) = when {
            prefix.take(2) == listOf(255, 254) -> Charsets.UTF_16LE to 2
            prefix.take(2) == listOf(254, 255) -> Charsets.UTF_16BE to 2
            prefix == listOf(239, 187, 191) -> Charsets.UTF_8 to 3
            else -> Charsets.UTF_8 to 0
        }
        val text = charset.newDecoder().decode(ByteBuffer.wrap(bytes, offset, bytes.size - offset)).toString()
        require('\u0000' !in text && !forbidden.containsMatchIn(text))
        val declared = declaration.find(text)?.groupValues?.get(2)?.uppercase(Locale.ROOT)
        require(declared == null || declared == charset.name() ||
            (declared == "UTF-16" && charset != Charsets.UTF_8))
        val handler = Reader()
        val parser = SAXParserFactory.newInstance().apply { isNamespaceAware = true; isValidating = false }
            .newSAXParser().xmlReader
        listOf("http://xml.org/sax/features/external-general-entities",
            "http://xml.org/sax/features/external-parameter-entities",
            "http://apache.org/xml/features/nonvalidating/load-external-dtd").forEach {
            try { parser.setFeature(it, false) } catch (_: SAXException) { /* Independently blocked above and below. */ }
        }
        parser.setEntityResolver { _, _ -> throw SAXException("external") }
        parser.contentHandler = handler
        parser.errorHandler = handler
        parser.parse(InputSource(StringReader(text)))
        require(handler.bodySeen)
        return Parsed(handler.feeds.values.toList(), handler.duplicates, handler.skipped)
    }

    private class Reader : DefaultHandler() {
        val feeds = linkedMapOf<String, Feed>()
        var duplicates = 0
        var skipped = 0
        var bodySeen = false
        private var inBody = false
        private var validParent = true
        private val allowed = ArrayDeque<Boolean>()
        private var depth = 0
        private var elements = 0
        private var candidates = 0

        override fun startElement(uri: String, name: String, qName: String?, attrs: Attributes) {
            depth++
            require(depth <= 32 && ++elements <= 10_000 && attrs.length <= 64)
            allowed.addLast(validParent)
            if (depth == 1) {
                require(uri.isEmpty() && name == "opml" && attrs.getValue("version") in setOf("1.0", "1.1", "2.0"))
            } else if (depth == 2) {
                inBody = uri.isEmpty() && name == "body"
                if (inBody) { require(!bodySeen); bodySeen = true }
            } else if (inBody) {
                val type = attrs.getValue("type").orEmpty().trim().lowercase(Locale.ROOT)
                validParent = validParent && uri.isEmpty() && name == "outline" && type !in setOf("include", "link")
                val url = attrs.getValue("xmlUrl")
                if (!validParent || (type != "rss" && (type.isNotEmpty() || url == null))) return
                require(++candidates <= MAX_FEEDS)
                val normalized = try { Link.https(url) } catch (_: Problem) { skipped++; return }
                val rawTitle = attrs.getValue("text").orEmpty().ifBlank { attrs.getValue("title").orEmpty() }
                if (feeds.putIfAbsent(normalized, Feed(normalized, title(rawTitle, normalized))) != null) duplicates++
            }
        }

        override fun error(e: SAXParseException) { throw e }
        override fun fatalError(e: SAXParseException) { throw e }

        override fun endElement(uri: String, name: String, qName: String?) {
            if (depth == 2) inBody = false
            validParent = allowed.removeLast()
            depth--
        }
    }

    fun preview(parsed: Parsed, existing: Collection<String>): Preview {
        val known = existing.mapNotNullTo(hashSetOf()) { try { Link.https(it) } catch (_: Problem) { null } }
        val additions = parsed.feeds.filter { it.url !in known }
        return Preview(additions, parsed.feeds.size - additions.size, parsed.duplicates, parsed.skipped)
    }

    fun safeLocation(url: String): String = URI.create(url).host.orEmpty()

    fun safeTitleForPreview(feed: Feed): String =
        if ('?' in feed.title || "://" in feed.title) safeLocation(feed.url) else feed.title

    private fun title(value: String, url: String): String {
        val clean = value.replace(unsafe, " ").trim().take(220)
        return (if (clean.lastOrNull()?.isHighSurrogate() == true) clean.dropLast(1) else clean)
            .ifBlank { safeLocation(url) }
    }

    fun export(feeds: Collection<Feed>): ByteArray {
        require(feeds.size <= MAX_FEEDS)
        val xml = buildString {
            append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
            append("<opml version=\"2.0\"><head><title>Castflow</title></head><body>\n")
            for (feed in feeds) {
                val url = Link.https(feed.url)
                append("<outline type=\"rss\" text=\"").append(escape(title(feed.title, url)))
                append("\" xmlUrl=\"").append(escape(url)).append("\"/>\n")
            }
            append("</body></opml>\n")
        }
        return xml.toByteArray(Charsets.UTF_8).also { require(it.size <= MAX_BYTES) }
    }

    private fun escape(value: String): String = buildString {
        for (char in value) append(when (char) {
            '&' -> "&amp;"; '<' -> "&lt;"; '>' -> "&gt;"; '"' -> "&quot;"; else -> char.toString()
        })
    }
}
