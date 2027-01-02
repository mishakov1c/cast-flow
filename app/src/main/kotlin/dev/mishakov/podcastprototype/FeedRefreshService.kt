// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype

import android.app.job.JobParameters
import android.app.job.JobService
import android.net.ConnectivityManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

/** Share the fast refresh path with the UI and rotate long/slow libraries. */
internal class FeedBatch(
    private val runtime: PlaybackRuntime,
    private val downloads: EpisodeDownloads,
    private val transport: Transport,
    private val selected: Podcast.Episode?,
    private val networkAllowed: () -> Boolean = { true },
    private val active: () -> Boolean
) {
    data class Result(val total: Int, val updated: Int, val next: Int,
                      val unchanged: Int = 0, val failed: Int = 0,
                      val episodes: List<Podcast.Episode> = emptyList())

    fun run(cursor: Int): Result? {
        if (!active() || !networkAllowed()) return null
        val end = SystemClock.elapsedRealtime() + TimeUnit.MINUTES.toMillis(6)
        val sources = runtime.disk.submit<List<String>> {
            runtime.store.opmlSubscriptions().map { it.url }
        }.get()
        if (sources.isEmpty()) return Result(0, 0, 0)
        val start = cursor.coerceIn(sources.indices)
        val ordered = sources.drop(start) + sources.take(start)
        val cancellation = RefreshCancellation(runtime.refreshDisconnects)
        val episodes = java.util.concurrent.ConcurrentLinkedQueue<Podcast.Episode>()
        val finished = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        var progress = RefreshProgress(sources.size)
        try {
            val result = FeedRefreshRunner(runtime, downloads, transport,
                { it.same(selected) }, { active() && SystemClock.elapsedRealtime() < end },
                networkAllowed, cancellation).run(ordered, { episodes.addAll(it) },
                { finished.add(it) }) { progress = it }
            if (!active() || !networkAllowed() || Thread.currentThread().isInterrupted) return null
            if (result == null && SystemClock.elapsedRealtime() < end) return null
            val completed = result ?: progress
            val next = if (result != null) start else
                (start + ordered.indexOfFirst { it !in finished }.coerceAtLeast(1)) % sources.size
            return Result(sources.size, completed.updated, next, completed.unchanged, completed.failed,
                episodes.toList())
        } finally { cancellation.cancel() }
    }
}

class FeedRefreshService : JobService() {
    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var running: JobParameters? = null
    private var task: Future<*>? = null

    override fun onStartJob(params: JobParameters): Boolean {
        if (params.jobId != FeedSchedule.ID || running != null) return false
        val options = FeedSchedule.read(this)
        if (options.hours == 0) return false
        val runtime = PlaybackRuntime.get(this)
        if (!runtime.canRefreshFeeds()) return false
        val generation = runtime.feedGeneration
        val selected = runtime.player.episode
        val downloads = EpisodeDownloads.get(this)
        val network = getSystemService(ConnectivityManager::class.java)
        val prefs = FeedSchedule.prefs(this)
        running = params
        val active = { running === params && generation == runtime.feedGeneration }
        task = worker.submit {
            var result: FeedBatch.Result? = null
            try {
                val transport = runtime.feedTransport
                val allowed = { !options.unmetered || !network.isActiveNetworkMetered }
                val batch = FeedBatch(runtime, downloads, transport, selected, allowed, active)
                if (allowed()) result = batch.run(prefs.getInt("cursor", 0))
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            } catch (_: Exception) {
                // Storage or network unavailable. Leave existing subscriptions and schedule intact.
            } finally {
                val outcome = result
                main.post {
                    if (running === params) {
                        if (active() && outcome != null && outcome.total > 0) {
                            prefs.edit().putLong("last", System.currentTimeMillis())
                                .putInt("updated", outcome.updated).putInt("total", outcome.total)
                                .putInt("unchanged", outcome.unchanged).putInt("failed", outcome.failed)
                                .putInt("cursor", outcome.next).apply()
                            EpisodeAlerts.postNew(this, outcome.episodes)
                        }
                        running = null
                        task = null
                        jobFinished(params, false)
                    }
                }
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        if (running?.jobId == params.jobId) cancel()
        return false
    }

    private fun cancel() {
        running = null
        task?.cancel(true)
        task = null
    }

    override fun onDestroy() {
        cancel()
        worker.shutdownNow()
        super.onDestroy()
    }
}
