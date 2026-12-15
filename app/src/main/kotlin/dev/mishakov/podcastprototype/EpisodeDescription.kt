// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype

/** Bounded conversion to inert text; does not build DOM, follow URLs or render HTML. */
internal object EpisodeDescription {
    const val RAW_LIMIT = 32_768
    const val TEXT_LIMIT = 12_000
    private val entity = Regex("""&(#x[0-9a-fA-F]{1,6}|#[0-9]{1,7}|[A-Za-z]{2,12});""")
    private val hidden = setOf("script", "style", "template", "noscript", "iframe", "svg", "object")
    private val blocks = setOf("p", "div", "section", "blockquote", "ul", "ol", "h1", "h2", "h3", "h4", "h5", "h6")
    private val named = mapOf("amp" to "&", "lt" to "<", "gt" to ">", "quot" to "\"", "apos" to "'",
        "nbsp" to " ", "mdash" to "—", "ndash" to "–", "hellip" to "…", "laquo" to "«", "raquo" to "»",
        "rsquo" to "’", "lsquo" to "‘", "ldquo" to "“", "rdquo" to "”", "bull" to "•")
    private val unsafe = Regex("[\\p{Cc}\\p{Cf}&&[^\\r\\n\\t]]")
    private val spacing = Regex("[\\p{Zs}\\t ]+")
    private val htmlSpacing = Regex("[\\r\\n\\t ]+")
    private val breaks = Regex("\\n{3,}")

    fun plain(raw: CharSequence): String {
        val input = raw.take(RAW_LIMIT).toString()
        val output = StringBuilder()
        val suppressed = ArrayDeque<String>()
        var cursor = 0
        var hasMarkup = false
        fun appendText(text: String) {
            // In markup, source indentation is a space, not another visible line break.
            // Preserve author-written paragraphs when the description is plain text.
            val segment = if (hasMarkup) text.replace(htmlSpacing, " ") else text
            output.append(entity.replace(segment) { m ->
                val key = m.groupValues[1]
                val code = when {
                    key.startsWith("#x") -> key.drop(2).toIntOrNull(16)
                    key.startsWith("#") -> key.drop(1).toIntOrNull()
                    else -> null
                }
                if (code != null) {
                    if (Character.isValidCodePoint(code) && code !in 0xD800..0xDFFF) String(Character.toChars(code)) else ""
                } else named[key] ?: m.value
            })
        }
        var scan = 0
        while (scan < input.length) {
            val start = input.indexOf('<', scan)
            if (start < 0) break
            scan = start + 1
            if (input.startsWith("<!--", start)) {
                if (suppressed.isEmpty()) appendText(input.substring(cursor, start))
                val end = input.indexOf("-->", start + 4)
                cursor = if (end < 0) input.length else end + 3
                scan = cursor
                continue
            }
            val close = input.getOrNull(scan) == '/'
            val nameStart = scan + if (close) 1 else 0
            if (input.getOrNull(nameStart)?.let { it in 'a'..'z' || it in 'A'..'Z' } != true) continue
            var end = nameStart
            while (end < input.length && (input[end].isLetterOrDigit() || input[end] in ":_-")) end++
            val name = input.substring(nameStart, end).lowercase().substringAfterLast(':')
            if (end < input.length && !input[end].isWhitespace() && input[end] !in "/>") continue
            var quote: Char? = null
            while (end < input.length) {
                val char = input[end]
                if (quote != null) {
                    if (char == quote) quote = null
                } else when (char) {
                    '\'', '"' -> quote = char
                    '<', '>' -> break
                }
                end++
            }
            if (end == input.length) break
            if (input[end] == '<') { scan = end; continue }
            val selfClosing = input.getOrNull(end - 1) == '/'
            hasMarkup = true
            if (suppressed.isEmpty()) appendText(input.substring(cursor, start))
            cursor = end + 1
            scan = cursor
            if (suppressed.isNotEmpty()) {
                if (close && name == suppressed.last()) suppressed.removeLast()
                else if (!close && name in hidden && !selfClosing) suppressed.addLast(name)
            } else when {
                name in hidden && !close && !selfClosing -> suppressed.addLast(name)
                name == "li" && !close -> output.append("\n• ")
                name == "li" || name == "br" -> output.append('\n')
                name in blocks -> output.append("\n\n")
            }
        }
        if (suppressed.isEmpty()) appendText(input.substring(cursor))
        val clean = output.toString().replace("\r\n", "\n").replace('\r', '\n').replace(unsafe, "")
            .lineSequence().joinToString("\n") { it.replace(spacing, " ").trim() }.replace(breaks, "\n\n").trim()
        if (clean.length <= TEXT_LIMIT) return if (clean.lastOrNull()?.isHighSurrogate() == true) clean.dropLast(1) else clean
        val cut = TEXT_LIMIT - 1
        return clean.take(if (clean[cut - 1].isHighSurrogate()) cut - 1 else cut).trimEnd() + "…"
    }
}
