// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype

import java.net.URI
import java.net.URISyntaxException
import java.util.Locale

object Link {
    const val MAX_CHARS = 4096
    private val name = Regex("[a-z0-9.-]+\\.[a-z][a-z0-9-]*")
    private val privateDomains = listOf(".local", ".localhost", ".internal", ".localdomain")
    private val extensions = listOf(".mp3", ".m4a", ".aac", ".ogg", ".opus", ".wav", ".flac")

    @JvmStatic
    @Throws(Problem::class)
    fun https(value: String?): String {
        if (value == null || value.length > MAX_CHARS) throw Problem(Problem.LINK)
        try {
            val uri = URI(value.trim { it <= ' ' })
            val host = uri.host?.lowercase(Locale.ROOT) ?: throw Problem(Problem.LINK)
            if (!"https".equals(uri.scheme, true) || uri.rawUserInfo != null ||
                uri.port == 0 || uri.port > 65535 || !name.matches(host) ||
                privateDomains.any { host.endsWith(it) }
            ) throw Problem(Problem.LINK)

            val address = buildString {
                append("https://").append(host)
                if (uri.port >= 0 && uri.port != 443) append(':').append(uri.port)
                append(uri.rawPath.ifEmpty { "/" })
                uri.rawQuery?.let { append('?').append(it) }
            }
            val result = URI(address).toASCIIString()
            if (result.length > MAX_CHARS) throw Problem(Problem.LINK)
            return result
        } catch (_: URISyntaxException) {
            throw Problem(Problem.LINK)
        } catch (_: IllegalArgumentException) {
            throw Problem(Problem.LINK)
        }
    }

    fun redirected(from: String, to: String?): String {
        if (to.isNullOrBlank() || to.length > MAX_CHARS) throw Problem(Problem.LINK)
        return try {
            https(URI.create(from).resolve(to.trim { it <= ' ' }).toASCIIString())
        } catch (_: IllegalArgumentException) {
            throw Problem(Problem.LINK)
        }
    }

    // Optional illustrations require no credentials or nonstandard HTTPS ports.
    // Recheck the canonical destination on every redirect; reject instead of
    // upgrading a clear-text link the publisher did not provide as HTTPS.
    internal fun artwork(value: String?): String {
        val safe = https(value)
        if (URI.create(safe).port != -1) throw Problem(Problem.LINK)
        return safe
    }

    internal fun artworkOrEmpty(value: String?) = try {
        artwork(value)
    } catch (_: Problem) {
        ""
    }

    fun playable(mime: String?, url: String): Boolean =
        when (mime.orEmpty().substringBefore(';').trim().lowercase(Locale.ROOT)) {
            "audio/mpeg", "audio/mp3", "audio/x-mp3", "audio/x-mpeg",
            "audio/aac", "audio/x-aac", "audio/aacp", "audio/mp4", "audio/m4a", "audio/x-m4a",
            "audio/ogg", "audio/opus", "audio/flac", "audio/x-flac", "audio/wav", "audio/x-wav" -> true
            "", "application/octet-stream", "application/ogg" -> {
                val path = URI.create(url).path.lowercase(Locale.ROOT)
                extensions.any { path.endsWith(it) }
            }
            else -> false
        }
}
