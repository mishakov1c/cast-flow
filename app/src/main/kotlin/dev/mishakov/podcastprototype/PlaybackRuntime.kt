// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import java.util.UUID
import java.util.concurrent.Executors

/**
 * One main-thread model shared by the service and every Activity instance.
 * Only an explicitly promoted media service may begin playback. No intent
 * ever contains a feed/episode URL; an Activity sends a one-use process nonce.
 */
internal class PlaybackRuntime private constructor(private val context: Context) : Playback.Listener {
    companion object {
        private var instance: PlaybackRuntime? = null

        fun get(context: Context): PlaybackRuntime = instance ?: PlaybackRuntime(context.applicationContext).also {
            instance = it
        }
    }

    internal data class Start(val ticket: String, val network: Transport)
    val store = Library(context)
    val disk = Executors.newSingleThreadExecutor()
    private val watchers = linkedMapOf<Playback.Listener, () -> Unit>()
    private val main = Handler(Looper.getMainLooper())
    private val downloads = EpisodeDownloads.get(context)
    private val preferences = context.getSharedPreferences("playback", Context.MODE_PRIVATE)
    private var service: EpisodePlaybackService? = null
    private var request: Start? = null
    private var restored = false
    private var engine: AndroidEngine? = null
    private var network: Transport? = null
    var selection = UUID.randomUUID().toString()
        private set
    val pending: Boolean get() = request != null
    val playingOrLoading: Boolean get() = player.playing || player.loading

    private val output = object : Playback.Output, Playback.VariableSpeed {
        private var speed = 10
        override fun prepare(address: String, events: Playback.Events) {
            val selected = requireNotNull(player.episode)
            val playerEngine = engine ?: AndroidEngine(
                network ?: Transport(),
                localCopy = { downloads.offline(selected) },
                localUnavailable = { downloads.unusable(selected) },
                wakeContext = context
            ).also { engine = it }
            playerEngine.prepare(address, events)
        }

        override fun speed(tenths: Int) { speed = tenths; engine?.speed(tenths) }
        override fun start() { engine?.let { it.speed(speed); it.start() } }
        override fun pause() { engine?.pause() }
        override fun seek(positionMs: Int) { engine?.seek(positionMs) }
        override fun release() {
            engine?.shutdown()
            engine = null
        }
    }

    val player: Playback = Playback(output, AndroidEngine.focus(context, ::pause), this,
        initialSpeed = preferences.getInt("speed10", 10),
        saveSpeed = { preferences.edit().putInt("speed10", it).apply() })

    fun watch(listener: Playback.Listener, persistenceError: () -> Unit) { watchers[listener] = persistenceError }
    fun unwatch(listener: Playback.Listener) { watchers.remove(listener) }

    fun restore(state: Library.State) {
        if (restored) return
        restored = true
        if (player.episode == null) state.last?.let { select(it, state.position(it)) }
    }

    fun select(episode: Podcast.Episode?, offset: Int) {
        restored = true
        request = null
        selection = UUID.randomUUID().toString()
        player.select(episode, offset)
    }

    fun toggle(transport: Transport, launch: (Intent) -> Boolean) {
        if (player.episode == null) return
        if (pending || playingOrLoading) {
            pause()
            return
        }
        val start = Start(UUID.randomUUID().toString(), transport)
        request = start
        changed(true)
        val requested = try {
            launch(Intent(context, EpisodePlaybackService::class.java)
                .setAction(EpisodePlaybackService.BEGIN)
                .putExtra(EpisodePlaybackService.TICKET, start.ticket))
        } catch (_: IllegalStateException) {
            false
        } catch (_: SecurityException) {
            false
        }
        if (!requested && request === start) {
            request = null
            player.failed(Problem.PLAYBACK_SERVICE)
        }
    }

    fun take(ticket: String?): Start? {
        val next = request?.takeIf { it.ticket == ticket } ?: return null
        request = null
        return next
    }

    fun attach(host: EpisodePlaybackService) { service = host }
    fun detach(host: EpisodePlaybackService) {
        if (service !== host) return
        service = null
        network = null
        player.stop()
        changed(true)
    }

    fun begin(transport: Transport? = null) {
        if (player.episode == null || playingOrLoading) return
        if (transport != null) network = transport
        player.toggle()
    }

    fun pause() {
        val cancelled = pending
        request = null
        if (playingOrLoading) player.pause() else if (cancelled) changed(true)
    }

    fun seek(value: Long) {
        if (pending) return
        player.seek(value)
        service?.refreshPosition()
    }

    fun stop() {
        request = null
        network = null
        player.stop()
        changed(true)
    }

    override fun changed(structural: Boolean) {
        service?.update(structural)
        watchers.keys.toList().forEach { it.changed(structural) }
    }

    override fun save(episode: Podcast.Episode, positionMs: Int) {
        watchers.keys.toList().forEach { it.save(episode, positionMs) }
        disk.execute {
            // No provider details, URLs or exceptions go to logs.
            try {
                store.position(episode, positionMs)
            } catch (_: RuntimeException) {
                main.post { watchers.values.toList().forEach { it() } }
            }
        }
    }
}
