// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.drawable.Icon
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock

/** Started only by an explicit play request. Never restarted to resume audio after a process death. */
class EpisodePlaybackService : Service() {
    companion object {
        internal const val BEGIN = "awesomecast.play.begin"
        internal const val TICKET = "ticket"
        internal const val CHANNEL = "episode-playback"
        internal const val NOTIFICATION = 8312
        internal const val BACK = "awesomecast.play.back15"
        internal const val AHEAD = "awesomecast.play.ahead30"
        private const val SELECTION = "selection"
        private const val PLAY = "awesomecast.play.resume"
        private const val PAUSE = "awesomecast.play.pause"
        private const val CLOSE = "awesomecast.play.close"
        private const val IDLE_TIMEOUT_MS = 300_000L
    }

    private val main = Handler(Looper.getMainLooper())
    private lateinit var runtime: PlaybackRuntime
    private lateinit var session: MediaSession
    private lateinit var notifications: NotificationManager
    private var foreground = false
    private var shown = false
    private var closing = false
    private var registered = false
    private var startId = 0
    private var lastState = 0L
    private var episodeShown = ""
    private var durationShown = -1
    private data class ArtworkKey(val selection: String, val episode: String, val podcast: String)
    private var artworkLoader: ArtworkLoader? = null
    private var artworkTransport: Transport? = null
    private var artworkKey: ArtworkKey? = null
    private var artworkPermit: ArtworkPermit? = null
    private var artworkBitmap: Bitmap? = null
    private var artworkRetry: Runnable? = null
    private val idle = Runnable { if (!runtime.playingOrLoading && !runtime.pending) finish() }
    private val verifyPaused = Runnable {
        if (!shown || closing || foreground || runtime.playingOrLoading || runtime.pending) return@Runnable
        // Android can finish detaching the old foreground notice after notify(Play).
        // Only repair an existing Pause action for this selection. A dismissed
        // notice or an action issued for another selection must stay untouched.
        val posted = try {
            notifications.activeNotifications.firstOrNull { it.id == NOTIFICATION && it.tag == null }
        } catch (_: RuntimeException) { null }
        val current = posted?.notification?.actions?.getOrNull(1)?.actionIntent ?: return@Runnable
        if (current == pauseAction().actionIntent) publishNotification()
    }
    private val noisy = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) runtime.pause()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    @Suppress("DEPRECATION")
    override fun onCreate() {
        super.onCreate()
        runtime = PlaybackRuntime.get(this)
        notifications = getSystemService(NotificationManager::class.java)
        notifications.createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.playback_channel), NotificationManager.IMPORTANCE_LOW)
        )
        session = MediaSession(this, "Castflow").apply {
            // The platform session receives wired/Bluetooth controls without
            // an exported media-button receiver or a cold-start fallback.
            setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS or MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS)
            setCallback(object : MediaSession.Callback() {
                override fun onPlay() { if (isActive) resume() }
                override fun onPause() { if (isActive) runtime.pause() }
                override fun onStop() { if (isActive) finish() }
                override fun onSeekTo(pos: Long) { if (isActive) runtime.seek(pos) }
                override fun onRewind() { if (isActive) skip(BACK) }
                override fun onFastForward() { if (isActive) skip(AHEAD) }
                override fun onCustomAction(action: String, extras: android.os.Bundle?) {
                    if (isActive) skip(action)
                }
            }, main)
            setSessionActivity(openApp())
        }
        runtime.attach(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        this.startId = startId
        val action = intent?.action
        if (action == BEGIN) {
            val request = runtime.take(intent?.getStringExtra(TICKET))
            if (request != null) {
                closing = false
                resume(request.network)
            } else if (!foreground) {
                // Android still expects promotion if the user cancelled
                // before a startForegroundService delivery arrived. No
                // MediaSession, metadata, audio focus or network on this path.
                if (raise(notification(false))) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    foreground = false
                    if (shown) update(true)
                }
                if (!shown && !runtime.pending) stopSelfResult(startId)
            }
        } else if (shown && !closing && intent?.getStringExtra(SELECTION) == runtime.selection) {
            when (action) {
                PLAY -> resume()
                PAUSE -> runtime.pause()
                BACK, AHEAD -> skip(requireNotNull(action))
                CLOSE -> if (!runtime.playingOrLoading && !runtime.pending) finish()
            }
        } else if (!shown && !runtime.playingOrLoading && !runtime.pending) {
            stopSelfResult(startId)
        }
        return START_NOT_STICKY
    }

    private fun resume(network: Transport? = null) {
        if (runtime.player.episode == null || runtime.playingOrLoading || closing) return
        main.removeCallbacks(idle)
        main.removeCallbacks(verifyPaused)
        session.isActive = true
        bindArtwork(network)
        metadata()
        state(PlaybackState.STATE_BUFFERING)
        // startForeground posts asynchronously. On resume the player is still paused
        // until begin() below. Both notifications must already offer Pause.
        if (!raise(notification(withSession = true, resuming = true))) {
            runtime.player.failed(Problem.PLAYBACK_SERVICE)
            finish()
            return
        }
        shown = true
        observeNoisy(true)
        // API 35+ requires the app to be on top or foreground for audio focus.
        // Promote first, even for an offline file or a resume from controls.
        runtime.begin(network)
    }

    private fun raise(status: Notification): Boolean = try {
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIFICATION, status, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        } else startForeground(NOTIFICATION, status)
        foreground = true
        true
    } catch (_: RuntimeException) {
        false
    }

    // Only a currently foreground, live session may select another local item at EOF.
    internal fun mayContinue(): Boolean = foreground && shown && !closing && session.isActive

    internal fun update(structural: Boolean) {
        if (!shown || closing) return
        val player = runtime.player
        if (player.episode == null || player.error != null) {
            finish()
            return
        }
        val artChanged = bindArtwork()
        if (episodeShown != runtime.selection || durationShown != player.duration || artChanged) metadata()
        val now = SystemClock.elapsedRealtime()
        if (structural || now - lastState >= 5_000L) refreshPosition()
        if (!structural) return
        if (runtime.playingOrLoading || runtime.pending) {
            main.removeCallbacks(idle)
            observeNoisy(true)
            publishNotification()
        } else {
            observeNoisy(false)
            if (foreground) {
                stopForeground(STOP_FOREGROUND_DETACH)
                foreground = false
                main.removeCallbacks(verifyPaused)
                main.postDelayed(verifyPaused, 500L)
            }
            publishNotification()
            main.removeCallbacks(idle)
            main.postDelayed(idle, IDLE_TIMEOUT_MS)
        }
    }

    internal fun refreshPosition() {
        if (!shown || closing || !session.isActive) return
        val player = runtime.player
        state(when {
            runtime.pending || player.loading -> PlaybackState.STATE_BUFFERING
            player.playing -> PlaybackState.STATE_PLAYING
            else -> PlaybackState.STATE_PAUSED
        })
    }

    private fun state(mode: Int) {
        val player = runtime.player
        val playing = mode == PlaybackState.STATE_PLAYING
        val waiting = mode == PlaybackState.STATE_BUFFERING
        val toggle = if (playing || waiting) PlaybackState.ACTION_PAUSE else PlaybackState.ACTION_PLAY
        val seek = if (waiting) 0L else PlaybackState.ACTION_SEEK_TO or
            PlaybackState.ACTION_REWIND or PlaybackState.ACTION_FAST_FORWARD
        val actions = PlaybackState.ACTION_STOP or PlaybackState.ACTION_PLAY_PAUSE or toggle or seek
        val state = PlaybackState.Builder().setActions(actions)
        if (!waiting) {
            state.addCustomAction(BACK, getString(R.string.playback_back15), R.drawable.ic_playback_rewind)
            state.addCustomAction(AHEAD, getString(R.string.playback_ahead30), R.drawable.ic_playback_forward)
        }
        lastState = SystemClock.elapsedRealtime()
        session.setPlaybackState(state.setState(mode, player.position.toLong(),
            if (playing) player.speedTenths / 10f else 0f, lastState).build())
    }

    /** Start/cache-bind artwork independently of audio promotion and decoder startup.
     * False means the same selection and RSS artwork sources are already bound. */
    private fun bindArtwork(network: Transport? = null): Boolean {
        val episode = runtime.player.episode ?: return false
        val (cover, podcastCover) = runtime.systemArtworkSources(episode)
        val key = ArtworkKey(runtime.selection, cover, podcastCover)
        val changed = key != artworkKey
        if (network != null && network !== artworkTransport) {
            artworkPermit?.visible = false
            artworkRetry?.let(main::removeCallbacks)
            artworkRetry = null
            artworkLoader?.close()
            artworkTransport = network
            artworkLoader = ArtworkLoader(applicationContext, network).apply { visible = true }
            artworkPermit = null
        }
        if (!changed && artworkPermit != null) return false
        if (changed) artworkBitmap = null // Never show the previous episode's artwork.
        artworkPermit?.visible = false
        artworkRetry?.let(main::removeCallbacks)
        artworkRetry = null
        artworkKey = key
        val loader = artworkLoader ?: ArtworkLoader(applicationContext, Transport()).apply { visible = true }
            .also { artworkLoader = it }
        val permit = ArtworkPermit().apply { visible = true }
        artworkPermit = permit
        val download = runtime.systemArtworkMayFetch(episode)
        var attempts = 0
        fun current() = !closing && permit.visible && artworkPermit === permit &&
            artworkKey == key && runtime.selection == key.selection
        fun submit() {
            if (!current()) return
            val accepted = loader.loadForMedia(cover, podcastCover, download, permit) { bitmap ->
                if (!current()) return@loadForMedia
                artworkBitmap = bitmap
                // A paused notice that was dismissed cannot be resurrected by an async image.
                if (canRefreshArtwork()) {
                    // Binder/notification failure is never an audio failure.
                    runCatching { metadata(); publishNotification() }
                }
            }
            if (!accepted && ++attempts < 80) {
                val retry = Runnable { artworkRetry = null; submit() }
                artworkRetry = retry
                main.postDelayed(retry, 250L)
            }
        }
        submit()
        return changed
    }

    private fun currentArtwork(): Bitmap? =
        artworkBitmap.takeIf { artworkKey?.selection == runtime.selection }

    private fun canRefreshArtwork(): Boolean {
        if (!shown || closing || !session.isActive) return false
        if (foreground) return true
        val existing = try {
            notifications.activeNotifications.firstOrNull { it.id == NOTIFICATION && it.tag == null }
        } catch (_: RuntimeException) { null }
        val toggle = existing?.notification?.actions?.getOrNull(1)?.actionIntent ?: return false
        return toggle == pauseAction().actionIntent ||
            toggle == action(PLAY, R.drawable.ic_playback_start, R.string.playback_play, 8315).actionIntent
    }

    private fun clearArtwork() {
        artworkPermit?.visible = false
        artworkPermit = null
        artworkRetry?.let(main::removeCallbacks)
        artworkRetry = null
        artworkLoader?.close()
        artworkLoader = null
        artworkTransport = null
        artworkKey = null
        artworkBitmap = null
    }

    private fun metadata() {
        val player = runtime.player
        val ep = player.episode ?: return
        episodeShown = runtime.selection
        durationShown = player.duration
        val data = MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_TITLE, ep.title.take(256))
            .putString(MediaMetadata.METADATA_KEY_ARTIST, ep.show.take(256))
            .putString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE, ep.title.take(256))
            .putString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE, ep.show.take(256))
            .putLong(MediaMetadata.METADATA_KEY_DURATION, player.duration.toLong())
        currentArtwork()?.let { bitmap ->
            data.putBitmap(MediaMetadata.METADATA_KEY_ART, bitmap)
                .putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, bitmap)
                .putBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON, bitmap)
        }
        session.setMetadata(data.build())
    }

    private fun skip(action: String) {
        if (runtime.player.loading || runtime.pending) return
        when (action) {
            BACK -> runtime.seek(runtime.player.position - 15_000L)
            AHEAD -> runtime.seek(runtime.player.position + 30_000L)
        }
    }

    private fun observeNoisy(active: Boolean) {
        if (active == registered) return
        if (active) {
            val filter = IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
            if (Build.VERSION.SDK_INT >= 33) registerReceiver(noisy, filter, Context.RECEIVER_NOT_EXPORTED)
            else registerReceiver(noisy, filter)
        } else unregisterReceiver(noisy)
        registered = active
    }

    // Media session notifications are exempt from Android 13's notification
    // permission; download notifications remain independent.
    @SuppressLint("MissingPermission") // A platform MediaStyle notice with a session token is exempt.
    private fun publishNotification() {
        if (shown) notifications.notify(NOTIFICATION, notification(true))
    }

    private fun openApp(): PendingIntent = PendingIntent.getActivity(this, NOTIFICATION,
        Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

    private fun action(command: String, icon: Int, label: Int, id: Int): Notification.Action {
        val intent = Intent(this, EpisodePlaybackService::class.java).setAction(command)
            // Distinct identities per selection ensure an old stale button
            // cannot operate on a later selected episode.
            .setData(android.net.Uri.fromParts("awesomecast-play", runtime.selection, null))
            .putExtra(SELECTION, runtime.selection)
        val pending = PendingIntent.getService(this, id, intent, PendingIntent.FLAG_IMMUTABLE)
        return Notification.Action.Builder(Icon.createWithResource(this, icon), getString(label), pending).build()
    }

    private fun pauseAction() = action(PAUSE, R.drawable.ic_playback_pause, R.string.playback_pause, 8314)

    private fun notification(withSession: Boolean, resuming: Boolean = false): Notification {
        val player = runtime.player
        val episode = if (withSession) player.episode else null
        val playing = withSession && (resuming || runtime.playingOrLoading)
        val builder = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_playback_notification)
            .setCategory(Notification.CATEGORY_TRANSPORT)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setContentTitle(episode?.title?.take(256) ?: getString(R.string.app_name))
            .setContentText(episode?.show?.take(256))
            .setContentIntent(openApp())
            .setShowWhen(false)
            .setOnlyAlertOnce(true)
            .setOngoing(playing)
        if (episode != null) {
            currentArtwork()?.let { builder.setLargeIcon(it) }
            builder.setStyle(Notification.MediaStyle().setMediaSession(session.sessionToken)
                .setShowActionsInCompactView(0, 1, 2))
                .addAction(action(BACK, R.drawable.ic_playback_rewind, R.string.playback_back15, 8313))
                .addAction(if (playing) pauseAction()
                    else action(PLAY, R.drawable.ic_playback_start, R.string.playback_play, 8315))
                .addAction(action(AHEAD, R.drawable.ic_playback_forward, R.string.playback_ahead30, 8316))
                .setDeleteIntent(action(CLOSE, R.drawable.ic_playback_pause, R.string.playback_close, 8317).actionIntent)
        }
        return builder.build()
    }

    private fun finish() {
        if (closing) return
        closing = true
        clearArtwork()
        main.removeCallbacks(verifyPaused)
        runtime.stop()
        main.removeCallbacks(idle)
        observeNoisy(false)
        session.isActive = false
        if (foreground) stopForeground(STOP_FOREGROUND_REMOVE)
        foreground = false
        shown = false
        notifications.cancel(NOTIFICATION)
        stopSelfResult(startId)
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (!runtime.playingOrLoading && !runtime.pending) finish()
    }

    override fun onDestroy() {
        closing = true
        clearArtwork()
        main.removeCallbacksAndMessages(null)
        observeNoisy(false)
        runtime.detach(this)
        session.release()
        if (foreground) stopForeground(STOP_FOREGROUND_REMOVE)
        notifications.cancel(NOTIFICATION)
        super.onDestroy()
    }
}
