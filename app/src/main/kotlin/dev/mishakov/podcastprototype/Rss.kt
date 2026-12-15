// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype

import java.io.StringReader
import java.nio.ByteBuffer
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
    const val MAX_BYTES = 8 * 1024 * 1024
    const val MAX_ITEMS = 300
    private val dtd = Regex("<!\\s*(?:DOCTYPE|ENTITY)\\b", RegexOption.IGNORE_CASE)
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
        val url = Link.https(source)
        if (bytes.size > MAX_BYTES) throw Problem(Problem.LIMIT)
        val xml = try {
            Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: CharacterCodingException) {
            throw Problem("Неизвестная кодировка. Для прототипа нужна лента UTF-8.")
        }
        // Pass only the checked character stream to SAX. Android does not implement
        // every JAXP switch, so the lexical check and throwing resolver are mandatory.
        if ('\u0000' in xml || dtd.containsMatchIn(xml)) throw Problem(Problem.UNSAFE)
        val reader = Reader()
        try {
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
                    // The independent checks above and below remain active.
                }
            }
            parser.setEntityResolver { _, _ -> throw SAXException("external") }
            parser.contentHandler = reader
            parser.errorHandler = reader
            parser.parse(InputSource(StringReader(xml.removePrefix("\uFEFF"))))
        } catch (_: Exception) {
            throw Problem(reader.failure ?: Problem.XML)
        }
        if (!reader.channel || reader.show.isEmpty()) throw Problem(Problem.FORMAT)
        if (reader.items.isEmpty()) throw Problem(Problem.EMPTY)
        return Podcast(url, reader.show, reader.items.map {
            Podcast.Episode(url, reader.show, it.title.ifEmpty { "Выпуск без названия" },
                it.audio, it.seconds, it.published, it.encoded.ifEmpty { it.description }, it.artwork.url)
        }, reader.artwork.url)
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

    private class Reader : DefaultHandler() {
        val items = mutableListOf<Item>()
        private val audio = mutableSetOf<String>()
        private val text = StringBuilder()
        var channel = false
        var show = ""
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

        private fun reject(reason: String): Nothing {
            failure = reason
            throw SAXException("rejected")
        }

        override fun startElement(uri: String, name: String, qName: String?, attrs: Attributes) {
            depth++
            elements++
            if (depth > 48 || elements > 160_000 || attrs.length > 120) reject(Problem.LIMIT)
            if (descriptionField && depth > recording) append("<$name>")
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
            recording = depth
            text.clear()
        }

        private val descriptionField get() = recording != 0 && (field == "description" || field == "encoded")

        private fun append(markup: String) {
            val left = EpisodeDescription.RAW_LIMIT - text.length
            if (left > 0) text.append(markup, 0, minOf(markup.length, left))
        }

        override fun characters(buffer: CharArray, start: Int, count: Int) {
            if (recording == 0) return
            val limit = if (descriptionField) EpisodeDescription.RAW_LIMIT
                else if (field == "show-artwork") Link.MAX_CHARS + 1
                else 1024
            if (text.length < limit) text.append(buffer, start, minOf(count, limit - text.length))
        }

        override fun endElement(uri: String, name: String, qName: String?) {
            if (descriptionField && depth > recording) append("</$name>")
            if (depth == recording) {
                val value = if (descriptionField) EpisodeDescription.plain(text) else displayText(text)
                when (field) {
                    "show" -> show = value
                    "title" -> item?.title = value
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
                item?.let { if (it.audio.isNotEmpty() && audio.add(it.audio)) items.add(it) }
                item = null
            }
            if (depth == 4) mediaGroup = false
            if (depth == 2) inChannel = false
            depth--
        }
    }
}
