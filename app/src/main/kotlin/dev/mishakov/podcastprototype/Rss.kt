// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype

import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.PushbackReader
import java.io.Reader as CharReader
import java.nio.charset.CharacterCodingException
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import javax.xml.parsers.SAXParserFactory
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.helpers.DefaultHandler

object Rss {
    const val MAX_BYTES = 32 * 1024 * 1024
    const val MAX_ITEMS = 300
    private const val MAX_GUID = 4096
    private val number = Regex("[0-9]{1,6}")
    private val utcSuffix = Regex(" UTC$", RegexOption.IGNORE_CASE)
    private val controls = Regex("[\\p{Cntrl}\\u202A-\\u202E\\u2066-\\u2069]+")
    private val spaces = Regex("\\s+")
    private const val ITUNES = "http://www.itunes.com/dtds/podcast-1.0.dtd"
    private const val ITUNES_HTTPS = "https://www.itunes.com/dtds/podcast-1.0.dtd"
    private const val MEDIA = "http://search.yahoo.com/mrss/"

    @JvmStatic
    @Throws(Problem::class)
    fun parse(source: String, bytes: ByteArray): Podcast {
        if (bytes.size > MAX_BYTES) throw Problem(Problem.LIMIT)
        return parse(source, ByteArrayInputStream(bytes))
    }

    /** Parse the full document, not a partially valid prefix. Only 300 playable items are retained. */
    @Throws(IOException::class)
    internal fun parse(source: String, input: InputStream, check: () -> Unit = {}): Podcast {
        val url = Link.https(source)
        val reader = Reader(check)
        try {
            // A strict UTF-8 character stream also prevents a declaration from
            // switching the decoder used by the lexical safety gate.
            val utf8 = PushbackReader(InputStreamReader(RssInput(input, check), Charsets.UTF_8.newDecoder()), 1)
            val first = utf8.read()
            if (first >= 0 && first != 0xfeff) utf8.unread(first)
            val parser = SAXParserFactory.newInstance().apply {
                isNamespaceAware = true
                isValidating = false
            }.newSAXParser().xmlReader
            for (feature in listOf(
                "http://xml.org/sax/features/external-general-entities",
                "http://xml.org/sax/features/external-parameter-entities",
                "http://apache.org/xml/features/nonvalidating/load-external-dtd"
            )) {
                try {
                    parser.setFeature(feature, false)
                } catch (_: SAXException) {
                    // Android does not support all switches. Keep the independent
                    // declaration gate and throwing resolver on every runtime.
                }
            }
            parser.setEntityResolver { _, _ -> throw Problem(Problem.UNSAFE) }
            parser.contentHandler = reader
            parser.errorHandler = reader
            parser.parse(InputSource(XmlGate(utf8, check)))
            check()
        } catch (error: Exception) {
            reader.failure?.let { throw Problem(it) }
            // SAX implementations may wrap errors thrown by the reader. Network,
            // byte-limit and timeout errors are not malformed XML.
            var cause: Throwable? = error
            repeat(12) {
                when (val current = cause) {
                    is CharacterCodingException -> throw Problem(Problem.ENCODING)
                    is IOException -> throw current
                    null -> return@repeat
                    else -> cause = current.cause
                }
            }
            throw Problem(Problem.XML)
        }
        if (!reader.channel || reader.show.isEmpty()) throw Problem(Problem.FORMAT)
        if (reader.items.isEmpty()) throw Problem(Problem.EMPTY)
        return Podcast(url, reader.show, reader.items.map {
            Podcast.Episode(url, reader.show, it.title.ifEmpty { "Выпуск без названия" },
                it.audio, it.seconds, it.published, it.encoded.ifEmpty { it.description }, it.artwork.url, it.page, it.guid)
        }, reader.artwork.url, reader.showDescription)
    }

    @JvmStatic
    fun duration(value: String): Int {
        val parts = value.trim().split(':')
        if (parts.size > 3) return 0
        var total = 0L
        for ((index, part) in parts.withIndex()) {
            if (!number.matches(part)) return 0
            val v = part.toInt()
            if (index > 0 && v >= 60) return 0
            total = total * 60 + v
        }
        return if (total > 604800) 0 else total.toInt()
    }

    @JvmStatic
    fun date(value: String): Long = try {
        ZonedDateTime.parse(value.trim().replaceFirst(utcSuffix, " GMT"),
            DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli()
    } catch (_: DateTimeParseException) {
        0L
    }

    private fun displayText(raw: CharSequence): String {
        val value = raw.toString().replace(controls, " ").replace(spaces, " ").trim()
        if (value.length <= 220) return value
        return value.take(if (value[218].isHighSurrogate()) 218 else 219) + "…"
    }

    private class Item {
        var title = ""
        var audio = ""
        var page = ""
        var guid = ""
        var guidSeen = false
        var seconds = 0
        var published = 0L
        var description = ""
        var encoded = ""
        val artwork = Art()
    }

    private class Art {
        var itunes = ""
        var media = ""
        var rss = ""
        val url get() = itunes.ifEmpty { media.ifEmpty { rss } }

        fun collect(uri: String, name: String, attrs: Attributes) {
            when {
                name == "image" && (uri == ITUNES || uri == ITUNES_HTTPS) && itunes.isEmpty() ->
                    itunes = Link.artworkOrEmpty(attrs.getValue("", "href"))
                name == "thumbnail" && uri == MEDIA && media.isEmpty() ->
                    media = Link.artworkOrEmpty(attrs.getValue("", "url"))
            }
        }
    }

    private class Reader(private val check: () -> Unit) : DefaultHandler() {
        val items = mutableListOf<Item>()
        private val identities = mutableMapOf<String, Item>()
        private val text = StringBuilder()
        var channel = false
        var show = ""
        var showDescription = ""
        val artwork = Art()
        var failure: String? = null
        private var inChannel = false
        private var depth = 0
        private var elements = 0
        private var recording = 0
        private var field = ""
        private var item: Item? = null
        private var showImage = false
        private var mediaGroup = false
        private var guidMarkup = false

        private fun reject(reason: String): Nothing {
            failure = reason
            throw SAXException("rejected")
        }

        override fun startElement(uri: String, name: String, qName: String?, attrs: Attributes) {
            if ((elements and 0xff) == 0) check()
            depth++
            elements++
            if (depth > 48 || elements > 160_000 || attrs.length > 120) reject(Problem.XML_LIMIT)
            if (descriptionField && depth > recording) append("<$name>")
            if (recording != 0 && field == "guid" && depth > recording) guidMarkup = true
            val plain = uri.isEmpty()
            when {
                depth == 1 -> {
                    if (!plain || name != "rss" || attrs.getValue("", "version") != "2.0") reject(Problem.FORMAT)
                }
                depth == 2 && plain && name == "channel" -> {
                    if (channel) reject(Problem.FORMAT)
                    channel = true
                    inChannel = true
                }
                inChannel && depth == 3 -> {
                    when {
                        plain && name == "title" -> begin("show")
                        plain && name == "description" -> begin("show-description")
                        plain && name == "item" && items.size < MAX_ITEMS -> item = Item()
                        plain && name == "image" -> showImage = true
                        else -> artwork.collect(uri, name, attrs)
                    }
                }
                inChannel && depth == 4 && showImage && plain && name == "url" && artwork.rss.isEmpty() ->
                    begin("show-artwork")
                inChannel && depth == 4 -> item?.let { current ->
                    when {
                        plain && (name == "title" || name == "pubDate") -> begin(name)
                        plain && name == "link" && current.page.isEmpty() -> begin("page")
                        plain && name == "guid" -> begin("guid")
                        plain && name == "description" -> begin("description")
                        name == "encoded" && uri == "http://purl.org/rss/1.0/modules/content/" -> begin("encoded")
                        name == "duration" && ("itunes.com" in uri || plain) -> begin("duration")
                        plain && name == "enclosure" && current.audio.isEmpty() -> {
                            try {
                                val url = Link.https(attrs.getValue("", "url"))
                                if (Link.playable(attrs.getValue("", "type"), url)) current.audio = url
                            } catch (_: Problem) {
                                // An unusable enclosure does not invalidate other episodes.
                            }
                        }
                        name == "group" && uri == MEDIA -> mediaGroup = true
                        else -> current.artwork.collect(uri, name, attrs)
                    }
                }
                inChannel && depth == 5 && mediaGroup -> item?.artwork?.collect(uri, name, attrs)
            }
        }

        private fun begin(tag: String) {
            field = tag
            if (tag == "guid") guidMarkup = false
            recording = depth
            text.clear()
        }

        private val descriptionField get() = recording != 0 && (field == "description" || field == "encoded" || field == "show-description")

        private fun append(markup: String) {
            val left = EpisodeDescription.RAW_LIMIT - text.length
            if (left > 0) text.append(markup, 0, minOf(markup.length, left))
        }

        override fun characters(buffer: CharArray, start: Int, count: Int) {
            if (recording == 0) return
            val limit = if (descriptionField) EpisodeDescription.RAW_LIMIT
                else if (field == "show-artwork" || field == "page") Link.MAX_CHARS + 1
                else if (field == "guid") MAX_GUID + 1
                else 1024
            if (text.length < limit) text.append(buffer, start, minOf(count, limit - text.length))
        }

        override fun endElement(uri: String, name: String, qName: String?) {
            if (descriptionField && depth > recording) append("</$name>")
            if (depth == recording) {
                val value = if (descriptionField) EpisodeDescription.plain(text) else displayText(text)
                when (field) {
                    "show" -> show = value
                    "show-description" -> showDescription = value.take(12_000)
                    "title" -> item?.title = value
                    "page" -> item?.page = EpisodeShare.publicLink(text.toString())
                    "guid" -> item?.let { current ->
                        // RSS GUID is opaque, not display text or a URL. Never truncate or normalize
                        // distinct identifiers into the same value.
                        val raw = text.toString()
                        val exact = raw.takeIf { !guidMarkup && it.isNotBlank() && it.length <= MAX_GUID } ?: ""
                        if (!current.guidSeen) current.guid = exact
                        else if (current.guid != exact) current.guid = ""
                        current.guidSeen = true
                    }
                    "pubDate" -> item?.published = date(value)
                    "duration" -> item?.seconds = duration(value)
                    "description" -> if (value.isNotEmpty()) item?.description = value
                    "encoded" -> if (value.isNotEmpty()) item?.encoded = value
                    "show-artwork" -> artwork.rss = Link.artworkOrEmpty(text.toString())
                }
                recording = 0
            }
            if (depth == 3) {
                showImage = false
                item?.let {
                    val identity = if (it.guid.isNotEmpty()) "guid:" + it.guid else "audio:" + it.audio
                    if (it.audio.isNotEmpty()) {
                        val before = identities[identity]
                        // A malformed feed that reuses an ID for conflicting episodes must not
                        // silently hide either one or rewrite the existing durable binding.
                        if (before != null && it.guid.isNotEmpty() &&
                            ((before.title.isNotBlank() && it.title.isNotBlank() && before.title != it.title) ||
                                (before.published > 0 && it.published > 0 && before.published != it.published) ||
                                (before.seconds > 0 && it.seconds > 0 && before.seconds != it.seconds) ||
                                (before.page.isNotBlank() && it.page.isNotBlank() && before.page != it.page)))
                            reject("RSS использует одинаковый GUID для разных выпусков. Обновление не применено.")
                        if (before == null) { identities[identity] = it; items.add(it) }
                        else if (it.guid.isNotEmpty()) {
                            // Accumulate missing evidence so later conflicting items cannot hide
                            // behind an earlier incomplete entry carrying the same GUID.
                            if (before.title.isBlank()) before.title = it.title
                            if (before.published <= 0) before.published = it.published
                            if (before.seconds <= 0) before.seconds = it.seconds
                            if (before.page.isBlank()) before.page = it.page
                        }
                    }
                }
                item = null
            }
            if (depth == 4) mediaGroup = false
            if (depth == 2) inChannel = false
            depth--
        }
    }
}

/** A separate bound is applied both before and after gzip expansion. */
internal class RssInput(private val input: InputStream, private val check: () -> Unit) : InputStream() {
    private var remaining = Rss.MAX_BYTES

    override fun read(): Int {
        check()
        val value = input.read()
        check()
        if (value >= 0 && remaining-- == 0) throw Problem(Problem.LIMIT)
        return value
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        check()
        val count = input.read(buffer, offset, minOf(length, remaining + 1))
        check()
        if (count == 0) throw IOException("Empty RSS read")
        if (count > remaining) throw Problem(Problem.LIMIT)
        if (count > 0) remaining -= count
        return count
    }

    override fun close() = input.close()
}

/**
 * Reject declarations before the XML parser receives them, even across read
 * boundaries. Only comments and literal CDATA are allowed after "<!".
 * Per-token bounds keep the parser's own attribute/text buffers bounded.
 */
private class XmlGate(private val source: CharReader, private val check: () -> Unit) : CharReader() {
    private enum class State { TEXT, OPEN, BANG, PREFIX, TAG, COMMENT, CDATA, PI }
    private var state = State.TEXT
    private var length = 0
    private var prefix = ""
    private var offset = 0
    private var next = State.COMMENT
    private var quote = '\u0000'
    private var previous = '\u0000'
    private var penultimate = '\u0000'

    override fun read(buffer: CharArray, start: Int, count: Int): Int {
        check()
        val size = source.read(buffer, start, count)
        check()
        if (size <= 0) return size
        for (i in start until start + size) inspect(buffer[i])
        return size
    }

    private fun normal() {
        state = State.TEXT
        length = 0
        previous = '\u0000'
        penultimate = '\u0000'
    }

    private fun begin(expected: String, body: State) {
        state = State.PREFIX
        prefix = expected
        offset = 0
        next = body
    }

    private fun inspect(char: Char) {
        if (char == '\u0000') throw Problem(Problem.UNSAFE)
        val maximum = if (state == State.TEXT || state == State.CDATA) 1_048_576 else 65_536
        if (++length > maximum) throw Problem(Problem.XML_LIMIT)
        when (state) {
            State.TEXT -> if (char == '<') {
                state = State.OPEN
                length = 1
            }
            State.OPEN -> when (char) {
                '!' -> state = State.BANG
                '?' -> state = State.PI
                else -> {
                    state = State.TAG
                    tag(char)
                }
            }
            State.BANG -> when (char) {
                '-' -> begin("-", State.COMMENT)
                '[' -> begin("CDATA[", State.CDATA)
                else -> throw Problem(Problem.UNSAFE)
            }
            State.PREFIX -> {
                if (char != prefix[offset++]) throw Problem(Problem.UNSAFE)
                if (offset == prefix.length) {
                    state = next
                    length = 0
                    previous = '\u0000'
                    penultimate = '\u0000'
                }
            }
            State.TAG -> tag(char)
            State.COMMENT -> ending(char, '-')
            State.CDATA -> ending(char, ']')
            State.PI -> if (char == '>' && previous == '?') normal() else previous = char
        }
    }

    private fun tag(char: Char) {
        if (quote != '\u0000') {
            if (char == quote) quote = '\u0000'
        } else if (char == '\'' || char == '"') quote = char
        else if (char == '>') normal()
    }

    private fun ending(char: Char, marker: Char) {
        if (char == '>' && previous == marker && penultimate == marker) normal()
        else {
            penultimate = previous
            previous = char
        }
    }

    override fun close() = source.close()
}
