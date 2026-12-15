// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaDataSource
import android.media.MediaPlayer
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.PowerManager
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.Future

/** All platform player operations run on a single decoder looper. */
class AndroidEngine @JvmOverloads constructor(
    private val network: Transport,
    private val localCopy: (String) -> File? = { null },
    private val localUnavailable: (String) -> Unit = {},
    private val wakeContext: Context? = null,
    private val allowNetworkFallback: Boolean = true
) : Playback.Output, Playback.VariableSpeed {
    companion object {
        private fun speech() = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()

        fun focus(context: Context, interrupted: () -> Unit): Playback.Focus {
            val audio = context.getSystemService(AudioManager::class.java)
            val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(speech())
                .setWillPauseWhenDucked(true)
                .setOnAudioFocusChangeListener({ change ->
                    when (change) {
                        AudioManager.AUDIOFOCUS_LOSS, AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
                        AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> interrupted()
                    }
                }, Handler(Looper.getMainLooper())).build()
            return object : Playback.Focus {
                override fun take(): Boolean = try {
                    audio?.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
                } catch (_: RuntimeException) {
                    false
                }

                override fun drop() {
                    audio?.abandonAudioFocusRequest(request)
                }
            }
        }

        @JvmStatic
        fun dataSource(audio: Transport.Audio): MediaDataSource = object : MediaDataSource() {
            @Throws(IOException::class)
            override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int = try {
                audio.readAt(position, buffer, offset, size)
            } catch (_: Exception) {
                // Provider errors can contain the user's private media URL.
                throw IOException("Audio unavailable")
            }

            override fun getSize() = audio.size()
            override fun close() = audio.close()
        }
    }

    private val ui = Handler(Looper.getMainLooper())
    private val thread = HandlerThread("Podcast decoder").apply { start() }
    private val codecs = Handler(thread.looper)
    private val reads = Executors.newFixedThreadPool(2)
    @Volatile private var download: Future<*>? = null
    @Volatile private var generation = 0
    private var player: MediaPlayer? = null
    private var input: MediaDataSource? = null
    private var events: Playback.Events? = null
    private var active = false
    private var desiredPlayback = false
    private var currentMs = 0
    @Volatile private var seekVersion = 0L
    private var requestedSeek = 0L
    private var completedSeek = 0L
    private var issuedSeek: Long? = null
    private var chosenSpeed = 10
    private var appliedSpeed = 10
    private var announcedPrepared = false
    private var decoderReady = false
    private var watchdog: Runnable? = null

    override fun prepare(address: String, events: Playback.Events) {
        val id = ++generation
        val initialSeek = seekVersion
        val local = try { localCopy(address) } catch (_: Exception) { null }
        codecs.post {
            if (generation != id) return@post
            desiredPlayback = false
            currentMs = 0
            requestedSeek = initialSeek
            completedSeek = initialSeek
            issuedSeek = null
            announcedPrepared = false
            if (local != null) {
                open(id, address, local, null, events)
            } else if (allowNetworkFallback) openNetwork(id, address, events)
            else ui.post { if (id == generation) events.failed(DOWNLOAD_MISSING) }
        }
        armWatchdog(id, events)
    }

    private fun armWatchdog(id: Int, target: Playback.Events) {
        watchdog?.let { ui.removeCallbacks(it) }
        val timeout = Runnable { if (generation == id) target.failed(Problem.WAIT) }
        watchdog = timeout
        ui.postDelayed(timeout, 50_000)
    }

    private fun openNetwork(id: Int, address: String, target: Playback.Events) {
        download = reads.submit {
            try {
                val audio = network.audio(address)
                if (generation != id || !codecs.post { open(id, address, null, audio, target) }) audio.close()
            } catch (e: Exception) {
                val reason = Problem.message(e, Problem.AUDIO)
                ui.post { if (id == generation) target.failed(reason) }
            }
        }
    }

    private fun open(
        id: Int, address: String, local: File?, stream: Transport.Audio?, target: Playback.Events
    ) {
        if (generation != id) {
            stream?.close()
            return
        }
        events = target
        val source = stream?.let(::dataSource)
        input = source
        fun rejected() {
            if (generation != id) return
            if (local == null) {
                fail(target)
                return
            }
            if (!allowNetworkFallback) {
                clearDecoder()
                ui.post {
                    if (id == generation) {
                        runCatching { localUnavailable(address) }
                        target.failed(DOWNLOAD_MISSING)
                    }
                }
                return
            }
            // One fallback, only after the local decoder rejected the file. Retain
            // the user's play/pause and seek commands while the network reopens.
            clearDecoder()
            events = target
            ui.post {
                if (id == generation) {
                    runCatching { localUnavailable(address) }
                    armWatchdog(id, target)
                }
            }
            openNetwork(id, address, target)
        }
        try {
            val decoder = MediaPlayer()
            player = decoder
            appliedSpeed = 10
            decoder.setAudioAttributes(speech())
            // MediaPlayer owns this partial wakelock only while actually playing.
            wakeContext?.let { decoder.setWakeMode(it, PowerManager.PARTIAL_WAKE_LOCK) }
            decoder.setOnSeekCompleteListener { mp ->
                if (generation != id || player !== mp) return@setOnSeekCompleteListener
                completedSeek = issuedSeek ?: return@setOnSeekCompleteListener
                issuedSeek = null
                if (requestedSeek != completedSeek) {
                    try { seekDecoder(mp) } catch (_: RuntimeException) { rejected() }
                }
            }
            decoder.setOnPreparedListener { mp ->
                if (generation != id || player !== mp) return@setOnPreparedListener
                try {
                    val length = mp.duration
                    decoderReady = true
                    if (announcedPrepared) {
                        if (currentMs > 0 || requestedSeek != completedSeek) seekDecoder(mp)
                        if (desiredPlayback) begin(mp)
                        ui.post { if (generation == id) watchdog?.let { ui.removeCallbacks(it) } }
                    } else {
                        announcedPrepared = true
                        ui.post {
                            if (id == generation) {
                                watchdog?.let { ui.removeCallbacks(it) }
                                target.prepared(length)
                            }
                        }
                    }
                } catch (_: RuntimeException) {
                    rejected()
                }
            }
            decoder.setOnCompletionListener { mp ->
                if (id == generation && player === mp) {
                    active = false
                    ui.post { if (id == generation) target.finished() }
                }
            }
            decoder.setOnErrorListener { mp, _, _ ->
                if (id == generation && player === mp) rejected()
                true
            }
            if (local != null) FileInputStream(local).use { decoder.setDataSource(it.fd) }
            else decoder.setDataSource(requireNotNull(source))
            decoder.prepareAsync()
        } catch (_: Exception) {
            rejected()
        }
    }

    private fun fail(target: Playback.Events?) {
        val id = generation
        if (target != null) ui.post { if (generation == id) target.failed(Problem.AUDIO) }
    }

    private fun clearDecoder() {
        active = false
        decoderReady = false
        issuedSeek = null
        codecs.removeCallbacks(progress)
        val oldPlayer = player
        val oldInput = input
        player = null
        input = null
        runCatching { oldPlayer?.release() }
        runCatching { oldInput?.close() }
    }

    private val progress = object : Runnable {
        override fun run() {
            val decoder = player ?: return
            val target = events ?: return
            if (!active) return
            try {
                if (issuedSeek == null && completedSeek == requestedSeek) {
                    val position = decoder.currentPosition
                    val duration = decoder.duration
                    val id = generation
                    val seek = completedSeek
                    currentMs = position
                    ui.post { if (generation == id && seekVersion == seek) target.tick(position, duration) }
                }
                codecs.postDelayed(this, 500)
            } catch (_: RuntimeException) {
                fail(target)
            }
        }
    }

    private fun command(work: () -> Unit) {
        val id = generation
        codecs.post {
            if (id != generation) return@post
            try {
                work()
            } catch (_: RuntimeException) {
                fail(events)
            }
        }
    }

    private fun applySpeed(decoder: MediaPlayer) {
        // A new decoder already starts at 1.0. Some implementations do not
        // expose playback parameters until after the first real rate change.
        if (chosenSpeed == appliedSpeed) return
        decoder.playbackParams = android.media.PlaybackParams().allowDefaults()
            .setSpeed(chosenSpeed / 10f).setPitch(1f)
        appliedSpeed = chosenSpeed
    }

    private fun begin(decoder: MediaPlayer) {
        // Applying nonzero PlaybackParams on a paused MediaPlayer may itself
        // start playback. Only touch those params for an actual play request.
        decoder.start()
        applySpeed(decoder)
        active = true
        codecs.removeCallbacks(progress)
        codecs.postDelayed(progress, 250)
    }

    override fun speed(tenths: Int) = command {
        if (tenths in 10..25) {
            chosenSpeed = tenths
            if (active && decoderReady) player?.let(::applySpeed)
        }
    }

    override fun start() = command {
        desiredPlayback = true
        if (decoderReady) player?.let(::begin)
    }

    override fun pause() = command {
        desiredPlayback = false
        if (active) {
            active = false
            codecs.removeCallbacks(progress)
            player?.pause()
        }
    }

    private fun seekDecoder(decoder: MediaPlayer) {
        val length = decoder.duration
        val target = if (length > 0) currentMs.coerceAtMost(length) else currentMs
        issuedSeek = requestedSeek
        decoder.seekTo(target.toLong(), MediaPlayer.SEEK_CLOSEST)
    }

    override fun seek(positionMs: Int) {
        val revision = ++seekVersion
        command {
            currentMs = positionMs
            requestedSeek = revision
            // MediaPlayer itself serialises seeks. Suppress old progress on
            // both loopers until the most recent position has landed.
            if (decoderReady && issuedSeek == null) player?.let(::seekDecoder)
        }
    }

    override fun release() {
        generation++
        watchdog?.let { ui.removeCallbacks(it) }
        download?.cancel(true)
        codecs.post {
            desiredPlayback = false
            clearDecoder()
            events = null
        }
    }

    fun shutdown() {
        release()
        reads.shutdownNow()
        thread.quitSafely()
    }
}
