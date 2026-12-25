// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype

import kotlin.math.abs

/** Main-thread controls. A callback from an earlier request must not modify its replacement. */
class Playback @JvmOverloads constructor(
    private val output: Output,
    private val focus: Focus,
    private val listener: Listener,
    initialSpeed: Int = 10,
    private val saveSpeed: (Int) -> Unit = {},
    private val onFinished: (Podcast.Episode) -> Boolean = { false }
) {
    interface VariableSpeed {
        fun speed(tenths: Int)
    }

    var speedTenths: Int = initialSpeed.takeIf { it in 10..25 } ?: 10
        private set

    fun setSpeed(tenths: Int) {
        if (tenths !in 10..25 || tenths == speedTenths) return
        speedTenths = tenths
        saveSpeed(tenths)
        if (playing) (output as? VariableSpeed)?.speed(tenths)
        listener.changed(true)
    }

    interface Events {
        fun prepared(durationMs: Int)
        fun tick(positionMs: Int, durationMs: Int)
        fun finished()
        fun failed(reason: String)
    }

    interface Output {
        fun prepare(address: String, events: Events)
        fun start()
        fun pause()
        fun seek(positionMs: Int)
        fun release()
    }

    interface Focus {
        fun take(): Boolean
        fun drop()
    }

    interface Listener {
        fun changed(structural: Boolean)
        fun save(episode: Podcast.Episode, positionMs: Int)
    }

    @Volatile @JvmField var episode: Podcast.Episode? = null
    @JvmField var position = 0
    @JvmField var duration = 0
    @JvmField var loading = false
    @JvmField var playing = false
    @JvmField var error: String? = null
    private var ready = false
    private var generation = 0
    private var saved = 0

    fun select(ep: Podcast.Episode?, offset: Int) {
        if (episode != null) stop()
        episode = ep
        error = null
        duration = (ep?.seconds ?: 0) * 1000
        position = offset.coerceAtLeast(0)
        saved = position
        listener.changed(true)
    }

    fun toggle() {
        val current = episode ?: return
        if (loading || playing) {
            pause()
            return
        }
        error = null
        if (ready) {
            start()
            return
        }
        val request = ++generation
        loading = true
        listener.changed(true)
        output.prepare(current.audio, object : Events {
            override fun prepared(durationMs: Int) {
                if (request != generation || !loading) return
                loading = false
                ready = true
                if (durationMs > 0) duration = durationMs
                if (duration > 0 && position >= duration - 300) position = 0
                if (position > 0) output.seek(position)
                start()
            }

            override fun tick(positionMs: Int, durationMs: Int) {
                if (request != generation || !playing) return
                if (durationMs > 0) duration = durationMs
                position = positionMs.coerceAtLeast(0)
                if (abs(position - saved) >= 5000) persist()
                listener.changed(false)
            }

            override fun finished() {
                // Pause, selection changes and Stop trump an EOF callback
                // that the decoder had already queued on the main looper.
                if (request != generation || !playing) return
                position = 0
                stop()
                if (episode?.let(onFinished) != true) listener.changed(true)
            }

            override fun failed(reason: String) {
                if (request == generation) this@Playback.failed(reason)
            }
        })
    }

    private fun start() {
        if (!focus.take()) {
            error = Problem.BUSY
            stop()
        } else {
            playing = true
            (output as? VariableSpeed)?.speed(speedTenths)
            output.start()
            persist()
        }
        listener.changed(true)
    }

    internal fun failed(reason: String) {
        stop()
        error = reason
        listener.changed(true)
    }

    fun pause() {
        if (loading) {
            stop()
            listener.changed(true)
            return
        }
        if (!playing) return
        playing = false
        output.pause()
        focus.drop()
        persist()
        listener.changed(true)
    }

    fun seek(value: Long) {
        if (episode == null || loading) return
        val limit = if (duration > 0) duration else Int.MAX_VALUE
        position = value.coerceIn(0L, limit.toLong()).toInt()
        if (ready) output.seek(position)
        persist()
        listener.changed(false)
    }

    fun stop() {
        generation++
        if (ready || loading) output.release()
        if (playing) focus.drop()
        if (ready || loading || playing) persist()
        loading = false
        ready = false
        playing = false
    }

    private fun persist() {
        saved = position
        episode?.let { listener.save(it, position) }
    }
}
