// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype

import java.net.URI
import java.net.HttpURLConnection
import java.io.InterruptedIOException
import java.util.Locale
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.ExecutorService
import java.util.concurrent.Future
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

internal data class FeedValidator(val endpoint: String, val etag: String?, val modified: String?) {
    val usable get() = etag != null || modified != null
}
internal data class FeedRead(val show: Podcast?, val validator: FeedValidator?)
internal enum class RefreshOutcome { UPDATED, UNCHANGED, FAILED }
internal data class FeedCommit(val outcome: RefreshOutcome, val episodes: List<Podcast.Episode> = emptyList())
internal data class RefreshProgress(val total: Int, val updated: Int = 0, val unchanged: Int = 0, val failed: Int = 0) {
    val done get() = updated + unchanged + failed
    fun add(outcome: RefreshOutcome) = when (outcome) {
        RefreshOutcome.UPDATED -> copy(updated = updated + 1)
        RefreshOutcome.UNCHANGED -> copy(unchanged = unchanged + 1)
        RefreshOutcome.FAILED -> copy(failed = failed + 1)
    }
}

/** Across foreground/background and canceled batches, including redirect destinations. */
internal class RefreshLimits {
    private val global = Semaphore(4, true)
    private val hosts = mutableMapOf<String, Semaphore>()
    fun acquire(url: String): () -> Unit {
        val host = host(url)
        val slot = synchronized(hosts) { hosts.getOrPut(host) { Semaphore(2, true) } }
        slot.acquire()
        try { global.acquire() } catch (e: InterruptedException) { slot.release(); throw e }
        return { global.release(); slot.release() }
    }
    companion object {
        fun host(source: String) = URI.create(source).host.orEmpty().lowercase(Locale.ROOT)
    }
}

/** Cancel sockets off the UI thread. Permits remain held until the worker exits. */
internal class RefreshCancellation(private val disconnects: ExecutorService) {
    private val connections = mutableSetOf<HttpURLConnection>()
    @Volatile private var canceled = false

    fun register(connection: HttpURLConnection) {
        synchronized(connections) {
            if (canceled) throw InterruptedIOException()
            connections.add(connection)
        }
    }

    fun finished(connection: HttpURLConnection) {
        synchronized(connections) { connections.remove(connection) }
    }

    fun cancel() {
        val open = synchronized(connections) {
            canceled = true
            connections.toList()
        }
        open.forEach { connection ->
            disconnects.execute { try { connection.disconnect() } catch (_: Exception) {} }
        }
    }
}

/** Submit only eligible initial hosts, so a blocked host does not occupy every worker. */
internal class ManualRefresh(private val workers: ExecutorService) {
    fun run(sources: List<String>, active: () -> Boolean, fetch: (String) -> RefreshOutcome,
            progress: (RefreshProgress) -> Unit): RefreshProgress? {
        val pending = sources.toMutableList()
        val counts = mutableMapOf<String, Int>()
        val completed = ExecutorCompletionService<RefreshOutcome>(workers)
        val running = mutableMapOf<Future<RefreshOutcome>, String>()
        var result = RefreshProgress(sources.size)
        try {
            while (pending.isNotEmpty() || running.isNotEmpty()) {
                if (!active() || Thread.currentThread().isInterrupted) return null
                while (running.size < 4) {
                    val index = pending.indexOfFirst { (counts[RefreshLimits.host(it)] ?: 0) < 2 }
                    if (index < 0) break
                    val source = pending.removeAt(index)
                    val host = RefreshLimits.host(source)
                    val task = completed.submit {
                        try { if (active()) fetch(source) else RefreshOutcome.FAILED }
                        catch (_: Exception) { RefreshOutcome.FAILED }
                    }
                    running[task] = host
                    counts[host] = (counts[host] ?: 0) + 1
                }
                val task = completed.poll(100, TimeUnit.MILLISECONDS) ?: continue
                val host = running.remove(task) ?: continue
                counts[host] = (counts[host] ?: 1) - 1
                if (!active()) return null
                result = result.add(task.get())
                progress(result)
            }
            return result
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return null
        } finally {
            running.keys.forEach { it.cancel(true) }
        }
    }
}

/** Common conditional-request and transactional commit path for foreground and scheduled batches. */
internal class FeedRefreshRunner(
    private val runtime: PlaybackRuntime,
    private val downloads: EpisodeDownloads,
    private val transport: Transport,
    private val keepPlaying: (Podcast.Episode) -> Boolean,
    private val active: () -> Boolean,
    private val networkAllowed: () -> Boolean = { true },
    private val cancellation: RefreshCancellation
) {
    fun run(sources: List<String>, onEpisodes: (List<Podcast.Episode>) -> Unit = {},
            onFinished: (String) -> Unit = {}, progress: (RefreshProgress) -> Unit): RefreshProgress? {
        if (!active() || !networkAllowed()) return null
        val snapshots = runtime.disk.submit<Map<String, Library.RefreshSnapshot?>> {
            sources.associateWith(runtime.store::refreshSnapshot)
        }.get()
        val allowed = { active() && networkAllowed() }
        return ManualRefresh(runtime.refreshWorkers).run(sources, allowed, { source ->
            try {
                val before = snapshots[source]
                if (before == null || !allowed()) RefreshOutcome.FAILED else {
                    fun read(validator: FeedValidator?) = transport.refreshFeed(
                        source, validator, active, networkAllowed, runtime.refreshLimits, cancellation)
                    fun commit(value: FeedRead): FeedCommit? = runtime.disk.submit<FeedCommit?> {
                        if (!allowed()) return@submit FeedCommit(RefreshOutcome.FAILED)
                        runtime.store.commitRefreshDetailed(source, before, value) { downloads.retain(it) || keepPlaying(it) }
                            .also { committed ->
                                if (committed?.outcome == RefreshOutcome.UPDATED) runtime.feedRevision++
                            }
                    }.get()
                    val outcome = commit(read(before.validator)) ?: if (allowed()) commit(read(null)) else null
                    if (outcome != null && outcome.episodes.isNotEmpty()) onEpisodes(outcome.episodes)
                    outcome?.outcome ?: RefreshOutcome.FAILED
                }
            } finally { onFinished(source) }
        }, progress)
    }
}
