// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype

import android.content.Intent
import java.net.URI

internal object EpisodeShare {
    const val LABEL = "Поделиться выпуском"

    // Do not forward signed download URLs or arbitrary feed query parameters.
    private val publicId = Regex("(?:p|id|i|episode)=[0-9]+")

    fun publicLink(raw: String): String {
        if (raw.isBlank()) return ""
        val url = try { Link.https(raw) } catch (_: Problem) { return "" }
        val uri = URI.create(url)
        if (uri.port != -1 || uri.rawQuery?.let { !publicId.matches(it) } == true) return ""
        return url
    }

    fun intent(episode: Podcast.Episode): Intent {
        val title = listOf(episode.show, episode.title).filter { it.isNotBlank() }.joinToString(" — ")
        val feed = publicLink(episode.source)
        val page = publicLink(episode.page)
        val link = if (page.isNotEmpty() && page != feed) page
            else publicLink(episode.audio).takeUnless { it == feed || '?' in it }.orEmpty()
        return Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, episode.title)
            putExtra(Intent.EXTRA_TEXT, if (link.isEmpty()) title else "$title\n$link")
        }
    }
}