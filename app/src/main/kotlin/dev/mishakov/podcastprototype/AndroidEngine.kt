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
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.Future

/** All platform player operations run on a single decoder looper. */
class AndroidEngine(private val network: Transport) : Playback.Output {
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
                override fun take(): Boolean =
                    audio?.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED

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
    private var download: Future<*>? = null
    @Volatile private var generation = 0
    private var player: MediaPlayer? = null
    private var input: MediaDataSource? = null
    private var events: Playback.Events? = null
    private var active = false
    private var watchdog: Runnable? = null

    override fun prepare(address: String, events: Playback.Events) {
        val id = ++generation
        val timeout = Runnable { if (generation == id) events.failed(Problem.WAIT) }
        watchdog = timeout
        ui.postDelayed(timeout, 50_000)
        download = reads.submit {
            try {
                val stream = network.audio(address)
                if (generation != id || !codecs.post { open(id, stream, events) }) stream.close()
            } catch (e: Exception) {
                val reason = Problem.message(e, Problem.AUDIO)
                ui.post { if (id == generation) events.failed(reason) }
            }
        }
    }

    private fun open(id: Int, stream: Transport.Audio, target: Playback.Events) {
        if (generation != id) {
            stream.close()
            return
        }
        events = target
        val source = dataSource(stream)
        input = source
        try {
            val decoder = MediaPlayer()
            player = decoder
            decoder.setAudioAttributes(speech())
            decoder.setOnPreparedListener { mp ->
                if (generation != id || player !== mp) return@setOnPreparedListener
                try {
                    val length = mp.duration
                    ui.post {
                        if (id == generation) {
                            watchdog?.let { ui.removeCallbacks(it) }
                            target.prepared(length)
                        }
                    }
                } catch (_: RuntimeException) {
                    fail(target)
                }
            }
            decoder.setOnCompletionListener { mp ->
                if (id == generation && player === mp) {
                    active = false
                    ui.post { target.finished() }
                }
            }
            decoder.setOnErrorListener { mp, _, _ ->
                if (id == generation && player === mp) {
                    active = false
                    fail(target)
                }
                true
            }
            decoder.setDataSource(source)
            decoder.prepareAsync()
        } catch (_: Exception) {
            fail(target)
        }
    }

    private fun fail(target: Playback.Events?) {
        if (target != null) ui.post { target.failed(Problem.AUDIO) }
    }

    private val progress = object : Runnable {
        override fun run() {
            val decoder = player ?: return
            val target = events ?: return
            if (!active) return
            try {
                val position = decoder.currentPosition
                val duration = decoder.duration
                ui.post { target.tick(position, duration) }
                codecs.postDelayed(this, 500)
            } catch (_: RuntimeException) {
                fail(target)
            }
        }
    }

    private fun command(work: (MediaPlayer) -> Unit) {
        val id = generation
        codecs.post {
            if (id != generation) return@post
            val decoder = player ?: return@post
            try {
                work(decoder)
            } catch (_: RuntimeException) {
                fail(events)
            }
        }
    }

    override fun start() = command {
        it.start()
        active = true
        codecs.removeCallbacks(progress)
        codecs.postDelayed(progress, 250)
    }

    override fun pause() = command {
        active = false
        codecs.removeCallbacks(progress)
        it.pause()
    }

    override fun seek(positionMs: Int) = command {
        it.seekTo(positionMs.toLong(), MediaPlayer.SEEK_CLOSEST)
    }

    override fun release() {
        generation++
        watchdog?.let { ui.removeCallbacks(it) }
        download?.cancel(true)
        codecs.post {
            active = false
            codecs.removeCallbacks(progress)
            player?.release()
            try {
                input?.close()
            } catch (_: IOException) {
                // Already released by the decoder.
            }
            player = null
            input = null
            events = null
        }
    }

    fun shutdown() {
        release()
        reads.shutdownNow()
        thread.quitSafely()
    }
}
