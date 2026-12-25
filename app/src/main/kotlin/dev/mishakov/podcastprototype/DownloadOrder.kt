// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype

import android.content.Context
import org.json.JSONArray

/** One persisted presentation/play-next order for completed files, independent of the transfer queue. */
internal class DownloadOrder(context: Context) {
    enum class Mode(val label: String) {
        OLDEST("Сначала старые"), NEWEST("Сначала новые"), MANUAL("Вручную")
    }

    private val preferences = context.applicationContext.getSharedPreferences("download-order", Context.MODE_PRIVATE)
    private val id = Regex("[0-9a-f]{64}")
    @Volatile private var ranks: List<String> = read()
    @Volatile var mode: Mode = runCatching {
        Mode.valueOf(preferences.getString("mode", Mode.OLDEST.name) ?: Mode.OLDEST.name)
    }.getOrDefault(Mode.OLDEST)
        private set

    private fun read(): List<String> = runCatching {
        val json = JSONArray(preferences.getString("ids", "[]") ?: "[]")
        require(json.length() <= LIMIT)
        List(json.length()) { json.getString(it) }.also { require(it.all(id::matches)) }.distinct()
    }.getOrDefault(emptyList())

    /** Absent dates always follow dated releases; equal dates have a deterministic episode-identity tie-break. */
    fun ordered(ready: List<Podcast.Episode>): List<Podcast.Episode> = when (mode) {
        Mode.OLDEST -> ready.sortedWith(compareBy<Podcast.Episode>({ it.published <= 0 }, { it.published.coerceAtLeast(0) }, ::episodeKey))
        Mode.NEWEST -> ready.sortedWith(compareBy<Podcast.Episode> { it.published <= 0 }
            .thenByDescending { it.published.coerceAtLeast(0) }.thenBy(::episodeKey))
        Mode.MANUAL -> manual(ready)
    }

    private fun manual(ready: List<Podcast.Episode>): List<Podcast.Episode> {
        val rank = ranks.withIndex().associate { it.value to it.index }
        return ready.sortedBy { episodeKeys(it).mapNotNull(rank::get).minOrNull() ?: Int.MAX_VALUE } // Preserve existing manual order.
    }

    /** Change only presentation mode. The durable manual ranks are never rewritten by date sorting. */
    fun changeMode(value: Mode): Boolean {
        if (mode == value) return true
        if (!preferences.edit().putString("mode", value.name).commit()) return false
        mode = value
        return true
    }

    fun move(ready: List<Podcast.Episode>, source: String, target: String): List<String>? {
        if (mode != Mode.MANUAL) return null
        val keys = manual(ready).map(::episodeKey).distinct().toMutableList()
        val from = keys.indexOf(source)
        val to = keys.indexOf(target)
        if (from < 0 || to < 0 || from == to || keys.size > LIMIT) return null
        keys.add(to, keys.removeAt(from))
        val current = ready.flatMapTo(hashSetOf(), ::episodeKeys)
        return (ranks.filterNot(current::contains) + keys).takeIf { it.size <= LIMIT }
    }

    fun adjacent(ready: List<Podcast.Episode>, current: Podcast.Episode,
                 listened: (Podcast.Episode) -> Boolean = { false }): Podcast.Episode? {
        val ordered = ordered(ready)
        val index = ordered.indexOfFirst { it.same(current) }
        return if (index < 0) null else ordered.asSequence().drop(index + 1).firstOrNull { !listened(it) }
    }

    /** The caller uses the shared disk executor. Publish the in-memory order only after durable commit. */
    fun replace(keys: List<String>): Boolean {
        if (keys.size > LIMIT || !keys.all(id::matches) || keys.toSet().size != keys.size) return false
        if (!preferences.edit().putString("ids", JSONArray(keys).toString()).commit()) return false
        ranks = keys.toList()
        return true
    }

    fun forget(episode: Podcast.Episode): Boolean {
        val keys = episodeKeys(episode).toSet()
        return ranks.none { it in keys } || replace(ranks.filterNot { it in keys })
    }

    private companion object { const val LIMIT = 50_000 }
}