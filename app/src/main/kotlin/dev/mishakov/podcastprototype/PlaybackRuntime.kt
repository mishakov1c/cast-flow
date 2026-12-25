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

        fun get(context: Context): PlaybackRuntime {
            val application = context.applicationContext
            // Activity and Service must share exactly this Application's store.
            // An isolated Application (e.g. a test profile) must not inherit it.
            return instance?.takeIf { it.context === application }
                ?: PlaybackRuntime(application).also { instance = it }
        }
    }

    internal data class Start(val ticket: String, val network: Transport)
    val store = Library(context)
    val disk = Executors.newSingleThreadExecutor()
    val refreshWorkers = Executors.newFixedThreadPool(4)
    val refreshDisconnects = Executors.newFixedThreadPool(4)
    val refreshLimits = RefreshLimits()
    // Main thread invalidates old HTTP work before entering the library.
    @Volatile var feedGeneration = 0L
    @Volatile var feedTransport = Transport()
    // Accessed only on the shared disk executor, after the refresh transaction.
    var feedRevision = 0L
    private data class Watcher(val persistenceError: () -> Unit, val listenedChanged: (Podcast.Episode, Boolean) -> Unit,
                               val blocksRefresh: () -> Boolean)
    private val watchers = linkedMapOf<Playback.Listener, Watcher>()
    private val main = Handler(Looper.getMainLooper())
    private val downloads = EpisodeDownloads.get(context)
    val order = DownloadOrder(context)
    private var library = Library.State()
    private var followsDownloads = false
    private var localOnly = false
    private var advancing = false
    private val preferences = context.getSharedPreferences("playback", Context.MODE_PRIVATE)
    private var service: EpisodePlaybackService? = null
    private var request: Start? = null
    private var restored = false
    private var engine: AndroidEngine? = null
    private var network: Transport? = null
    var selection = UUID.randomUUID().toString()
        private set
    val pending: Boolean get() = request != null || advancing
    val playingOrLoading: Boolean get() = player.playing || player.loading

    private val output = object : Playback.Output, Playback.VariableSpeed {
        private var speed = 10
        override fun prepare(address: String, events: Playback.Events) {
            val selected = requireNotNull(player.episode)
            var localFile: java.io.File? = null
            val playerEngine = engine ?: AndroidEngine(
                network ?: Transport(),
                localCopy = { downloads.offline(selected).also { localFile = it } },
                localUnavailable = { downloads.unusable(selected, localFile) },
                wakeContext = context,
                allowNetworkFallback = !localOnly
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
        saveSpeed = { preferences.edit().putInt("speed10", it).apply() },
        onFinished = ::completed)

    fun watch(listener: Playback.Listener, persistenceError: () -> Unit,
              listenedChanged: (Podcast.Episode, Boolean) -> Unit, blocksRefresh: () -> Boolean) {
        watchers[listener] = Watcher(persistenceError, listenedChanged, blocksRefresh)
    }

    fun canRefreshFeeds() = watchers.values.none { it.blocksRefresh() }

    fun updateLibrary(state: Library.State) {
        library = state
        // Refresh the model's metadata/URL without selecting again, stopping, or changing
        // the decoder or current position. Active network/physical file handles stay open.
        player.episode?.let { selected -> state.canonical(selected)?.let { current ->
            player.episode = current
            if (followsDownloads) rememberOrigin(current, true)
        } }
    }

    fun readyDownloads(items: List<Podcast.Episode>): List<Podcast.Episode> =
        items.filter { downloads.offline(it) != null }

    /** Read current RSS metadata without any disk/network operation on the playback thread. */
    internal fun systemArtworkSources(episode: Podcast.Episode): Pair<String, String> {
        val current = library.canonical(episode) ?: episode
        return current.artwork to library.shows[episode.source]?.artwork.orEmpty()
    }

    /** Downloaded/offline-only listening must not start a cover network request. */
    internal fun systemArtworkMayFetch(episode: Podcast.Episode): Boolean =
        !localOnly && downloads.offline(episode) == null

    fun setOrigin(downloaded: Boolean) {
        rememberOrigin(player.episode, downloaded)
        localOnly = downloaded
    }

    private fun rememberOrigin(episode: Podcast.Episode?, downloaded: Boolean) {
        followsDownloads = downloaded
        val editor = preferences.edit()
        if (downloaded && episode != null) editor.putString("downloads-origin", episodeKey(episode))
        else editor.remove("downloads-origin")
        editor.apply()
    }
    fun unwatch(listener: Playback.Listener) { watchers.remove(listener) }

    fun restore(state: Library.State) {
        if (restored) return
        restored = true
        if (player.episode == null) state.last?.let {
            val downloaded = preferences.getString("downloads-origin", "") in episodeKeys(it) &&
                downloads.offline(it) != null
            select(it, state.position(it), downloaded = downloaded)
        }
    }

    fun select(episode: Podcast.Episode?, offset: Int, downloaded: Boolean = false, offlineOnly: Boolean = false) {
        restored = true
        request = null
        rememberOrigin(episode, downloaded)
        localOnly = downloaded || offlineOnly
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
        advancing = false
        network = null
        player.stop()
        changed(true)
    }

    private fun completed(episode: Podcast.Episode): Boolean {
        markListened(episode, true)
        if (!followsDownloads || request != null || service?.mayContinue() != true) return false
        val next = order.adjacent(readyDownloads(library.feed), episode, library::listenedTo) ?: return false
        // Keep this already foreground session alive across EOF. Never request
        // a new service or a network source for a following downloaded item.
        advancing = true
        return try {
            select(next, library.position(next), downloaded = true, offlineOnly = true)
            begin()
            playingOrLoading
        } finally {
            advancing = false
        }
    }

    fun markListened(episode: Podcast.Episode, value: Boolean) {
        disk.execute {
            val saved = try { store.markListened(episode, value) } catch (_: RuntimeException) { false }
            main.post {
                if (!saved) {
                    watchers.values.toList().forEach { it.persistenceError() }
                    return@post
                }
                val id = library.canonicalKey(episode)
                if (value) library.listened.add(id) else library.listened.remove(id)
                watchers.values.toList().forEach { it.listenedChanged(episode, value) }
            }
        }
    }

    override fun changed(structural: Boolean) {
        service?.update(structural)
        watchers.keys.toList().forEach { it.changed(structural) }
    }

    override fun save(episode: Podcast.Episode, positionMs: Int) {
        // The service can outlive every Activity; keep the runtime snapshot up-to-date independently.
        library.positions.entries.removeIf { it.key.same(episode) }
        if (positionMs > 0) library.positions[episode] = positionMs
        watchers.keys.toList().forEach { it.save(episode, positionMs) }
        disk.execute {
            // No provider details, URLs or exceptions go to logs.
            try {
                store.position(episode, positionMs)
            } catch (_: RuntimeException) {
                main.post { watchers.values.toList().forEach { it.persistenceError() } }
            }
        }
    }
}
