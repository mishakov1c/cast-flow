// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype

import android.content.Context
import org.json.JSONArray

/** Presentation/play-next order for completed files; unrelated to EpisodeDownloads' task queue. */
internal class DownloadOrder(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences("download-order", Context.MODE_PRIVATE)
    private val id = Regex("[0-9a-f]{64}")
    @Volatile private var ranks: List<String> = read()

    private fun read(): List<String> = runCatching {
        val json = JSONArray(preferences.getString("ids", "[]") ?: "[]")
        require(json.length() <= LIMIT)
        List(json.length()) { json.getString(it) }.also { require(it.all(id::matches)) }.distinct()
    }.getOrDefault(emptyList())

    fun ordered(ready: List<Podcast.Episode>): List<Podcast.Episode> {
        val rank = ranks.withIndex().associate { it.value to it.index }
        return ready.sortedBy { rank[episodeKey(it)] ?: Int.MAX_VALUE } // Original presentation order for new files.
    }

    fun move(ready: List<Podcast.Episode>, source: String, target: String): List<String>? {
        val keys = ordered(ready).map(::episodeKey).distinct().toMutableList()
        val from = keys.indexOf(source)
        val to = keys.indexOf(target)
        if (from < 0 || to < 0 || from == to || keys.size > LIMIT) return null
        keys.add(to, keys.removeAt(from))
        val current = keys.toHashSet()
        return (ranks.filterNot(current::contains) + keys).takeIf { it.size <= LIMIT }
    }

    fun adjacent(ready: List<Podcast.Episode>, current: Podcast.Episode): Podcast.Episode? {
        val ordered = ordered(ready)
        val index = ordered.indexOfFirst { it.same(current) }
        return if (index < 0) null else ordered.getOrNull(index + 1)
    }

    /** The caller uses the shared disk executor. Publish the in-memory order only after durable commit. */
    fun replace(keys: List<String>): Boolean {
        if (keys.size > LIMIT || !keys.all(id::matches) || keys.toSet().size != keys.size) return false
        if (!preferences.edit().putString("ids", JSONArray(keys).toString()).commit()) return false
        ranks = keys.toList()
        return true
    }

    fun forget(episode: Podcast.Episode): Boolean {
        val key = episodeKey(episode)
        return key !in ranks || replace(ranks.filterNot { it == key })
    }

    private companion object { const val LIMIT = 50_000 }
}
