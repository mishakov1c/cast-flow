// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype

import java.security.MessageDigest

/** Stable local anchors and opaque publisher IDs are intentionally independent of enclosure URLs. */
internal object EpisodeIdentity {
    data class Stored(val episode: Podcast.Episode, val canonical: String, val position: Long,
                      val touched: Long, val listened: Int)
    data class Group(val members: List<Stored>, val canonical: String, val guid: String,
                     val latest: String) {
        val anchors = members.map { it.episode.storageAudio }.toSet()
        val primary = members.firstOrNull { it.episode.storageAudio == canonical } ?: members.first()
    }
    data class Resolved(val episode: Podcast.Episode, val anchor: String, val aliases: List<Stored>,
                        val position: Long, val touched: Long, val listened: Int)

    /** Matching legacy rows by title alone is unsafe, including identical titles of distinct episodes. */
    private fun fingerprint(ep: Podcast.Episode) =
        if (ep.title.isNotBlank() && ep.title != "Выпуск без названия" && !ep.title.endsWith("…") && ep.published > 0 && ep.seconds > 0)
            Triple(ep.title, ep.published, ep.seconds) else null
    private fun corroborates(a: Podcast.Episode, b: Podcast.Episode): Boolean =
        fingerprint(a)?.let { it == fingerprint(b) } == true &&
            (a.page.isEmpty() || b.page.isEmpty() || a.page == b.page)

    fun resolve(source: String, incoming: List<Podcast.Episode>, existing: List<Stored>,
                keepOffline: (Podcast.Episode) -> Boolean): List<Resolved> {
        val known = existing.mapTo(hashSetOf()) { it.episode.storageAudio }
        val groups = existing.groupBy { if (it.canonical in known) it.canonical else it.episode.storageAudio }
            .map { (canonical, members) ->
                val primary = members.first { it.episode.storageAudio == canonical }
                Group(members, canonical, primary.episode.guid, primary.episode.audio)
            }
        val claimed = HashSet<String>()
        val used = known.toMutableSet()
        val result = mutableListOf<Resolved>()
        for (items in incoming.filter { it.guid.isNotEmpty() }.groupBy { it.guid }.values) {
            val first = items.first()
            if (items.any { other ->
                    (first.title.isNotBlank() && other.title.isNotBlank() && first.title != other.title) ||
                    (first.published > 0 && other.published > 0 && first.published != other.published) ||
                    (first.seconds > 0 && other.seconds > 0 && first.seconds != other.seconds) ||
                    (first.page.isNotBlank() && other.page.isNotBlank() && first.page != other.page)
                }) throw Problem("RSS использует одинаковый GUID для разных выпусков. Обновление не применено.")
        }
        val unique = incoming.distinctBy { if (it.guid.isNotEmpty()) "g:" + it.guid else "a:" + it.audio }
        val fingerprints = unique.groupingBy(::fingerprint).eachCount()
        for (episode in unique) {
            val compatible = groups.filter { it.canonical !in claimed &&
                (episode.guid.isEmpty() || it.guid.isEmpty() || episode.guid == it.guid) }
            val strong = compatible.filter { episode.guid.isNotEmpty() && episode.guid == it.guid }
            // Exact URL is useful only if it does not ambiguously name multiple distinct publisher IDs.
            val exact = compatible.filter { it.latest == episode.audio || episode.audio in it.anchors }
                .filterNot { group -> unique.any { other -> other !== episode && other.audio == episode.audio &&
                    other.guid.isNotEmpty() && other.guid == group.guid && episode.guid != group.guid } }
            val match = when {
                strong.isNotEmpty() -> strong
                exact.size == 1 -> exact
                else -> emptyList()
            }.toMutableList()
            // One extra legacy match is safe when the positive fingerprint is unique in this RSS
            // snapshot and no other current item claims its URL or its GUID. Contradictions and
            // multiple possible old candidates are deliberately not collapsed.
            if (fingerprint(episode) != null && fingerprints[fingerprint(episode)] == 1 && exact.size <= 1) {
                val legacy = compatible.filter { it.guid.isEmpty() && it !in match &&
                    corroborates(episode, it.primary.episode) &&
                    unique.none { other -> other !== episode &&
                        (other.audio == it.latest || other.audio in it.anchors) } }
                if (legacy.size == 1) match += legacy.single()
            }
            match.forEach { claimed += it.canonical }
            val records = match.flatMap { it.members }
            val preferred = match.firstOrNull { group -> group.members.any { keepOffline(it.episode) } }
                ?: match.firstOrNull { it.guid.isNotEmpty() } ?: match.firstOrNull()
            val anchor = preferred?.canonical ?: allocate(episode.audio, episode.guid, used)
            used += anchor
            val prior = match.map { it.primary }.maxWithOrNull(compareBy<Stored>({ it.touched }, { it.position }))
            val guid = episode.guid.ifEmpty { preferred?.guid.orEmpty() }
            val previous = records.firstOrNull { it.episode.storageAudio == anchor }?.episode
            val latest = Podcast.Episode(source, episode.show, episode.title, episode.audio, episode.seconds,
                episode.published, episode.description.ifEmpty { previous?.description.orEmpty() },
                episode.artwork, episode.page, guid, anchor)
            result += Resolved(latest, anchor, records.filter { it.episode.storageAudio != anchor },
                prior?.position ?: 0, prior?.touched ?: 0, if (match.any { it.primary.listened != 0 }) 1 else 0)
        }
        // Retain old published episodes only for user state or a local/in-flight file,
        // retaining every hidden alias as well as the visible canonical key.
        for (group in groups.filter { it.canonical !in claimed }) {
            if (group.members.none { it.position > 0 || it.touched > 0 || it.listened != 0 || keepOffline(it.episode) }) continue
            val old = group.primary
            result += Resolved(old.episode, group.canonical, group.members.filter { it !== old },
                old.position, old.touched, old.listened)
        }
        return result
    }

    private fun allocate(url: String, guid: String, used: Set<String>): String {
        if (url !in used) return url
        // Distinct IDs may legitimately share an enclosure. A fragment-only local anchor cannot
        // change the network address (Link.https strips fragments) even in an older binary.
        val token = MessageDigest.getInstance("SHA-256").digest(guid.encodeToByteArray())
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        var i = 0
        while (true) {
            val anchor = "$url#castflow-identity-$token-${i++}"
            if (anchor !in used) return anchor
        }
    }
}
