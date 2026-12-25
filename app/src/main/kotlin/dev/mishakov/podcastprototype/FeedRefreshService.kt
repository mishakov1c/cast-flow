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

/** Fetch one feed at a time. The cursor prevents slow sources starving the tail of a large library. */
internal class FeedBatch(
    private val runtime: PlaybackRuntime,
    private val downloads: EpisodeDownloads,
    private val transport: Transport,
    private val selected: Podcast.Episode?,
    private val networkAllowed: () -> Boolean = { true },
    private val active: () -> Boolean
) {
    data class Result(val total: Int, val updated: Int, val next: Int)

    fun run(cursor: Int): Result? {
        if (!active()) return null
        val end = SystemClock.elapsedRealtime() + TimeUnit.MINUTES.toMillis(6)
        val sources = runtime.disk.submit<List<String>> {
            runtime.store.opmlSubscriptions().map { it.url }
        }.get()
        if (sources.isEmpty()) return Result(0, 0, 0)
        val start = cursor.coerceIn(sources.indices)
        var updated = 0
        var attempted = 0
        while (attempted < sources.size && SystemClock.elapsedRealtime() < end) {
            if (Thread.currentThread().isInterrupted || !active() || !networkAllowed()) return null
            val source = sources[(start + attempted) % sources.size]
            attempted++
            try {
                val feed = requireNotNull(transport.refreshFeed(source, null, active, networkAllowed, runtime.refreshLimits).show)
                if (!active()) return null
                val saved = runtime.disk.submit<Boolean> {
                    if (!active()) return@submit false
                    // Use the existing refresh-only transaction. It never recreates a removed feed.
                    runtime.store.save(feed, true) { downloads.retain(it) || it.same(selected) }
                    runtime.feedRevision++
                    true
                }.get()
                if (!saved) return null
                updated++
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                return null
            } catch (_: Exception) {
                // Never log feed URLs, exception messages or contents. Retry next cycle.
            }
        }
        if (!active() || Thread.currentThread().isInterrupted) return null
        return Result(sources.size, updated, (start + attempted) % sources.size)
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
                                .putInt("cursor", outcome.next).apply()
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
