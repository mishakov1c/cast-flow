// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype

import android.app.AlertDialog
import android.content.res.ColorStateList
import android.graphics.Color
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.TextView
import dev.mishakov.podcastprototype.Design.Companion.ALL
import dev.mishakov.podcastprototype.Design.Companion.AUTO
import java.util.Locale
import kotlin.math.roundToInt

class PlayerPanel(private val app: MainActivity, private val d: Design) {
    companion object {
        fun glyph(p: Playback, pending: Boolean = false): String = when {
            p.loading || pending -> "stop"
            p.playing -> "pause"
            else -> "play"
        }

        fun action(p: Playback, pending: Boolean = false): String = when {
            p.loading || pending -> "Отменить загрузку"
            p.playing -> "Пауза"
            else -> "Воспроизвести"
        }

        fun clock(ms: Int): String {
            val seconds = maxOf(0, ms / 1000)
            val h = seconds / 3600
            return if (h > 0) String.format(Locale.ROOT, "%d:%02d:%02d", h, seconds / 60 % 60, seconds % 60)
            else String.format(Locale.ROOT, "%d:%02d", seconds / 60, seconds % 60)
        }
    }

    private val player = app.player
    private var mini: LinearLayout? = null
    private lateinit var artwork: LinearLayout
    private lateinit var title: TextView
    private lateinit var caption: TextView
    private lateinit var status: TextView
    private lateinit var elapsed: TextView
    private lateinit var length: TextView
    private var progress: ProgressBar? = null
    private var seek: SeekBar? = null
    private var primary: Design.Symbol? = null
    private lateinit var back: Design.Symbol
    private lateinit var ahead: Design.Symbol
    private var bound: Podcast.Episode? = null
    private var dragging = false
    private var speed: TextView? = null

    private fun speedText(value: Int) = (value / 10).toString() + "," + (value % 10) + "×"

    private fun selectSpeed() {
        val options = (10..25).map(::speedText).toTypedArray()
        AlertDialog.Builder(app).setTitle("Скорость воспроизведения")
            .setSingleChoiceItems(options, player.speedTenths - 10) { dialog, index ->
                player.setSpeed(index + 10)
                dialog.dismiss()
            }
            .setNegativeButton("Отмена", null).show()
    }

    fun small(shell: LinearLayout) {
        val bar = d.line(shell, d.box(false))
        mini = bar
        bar.setBackgroundColor(d.card)
        progress = d.add(bar, ProgressBar(app, null, android.R.attr.progressBarStyleHorizontal), ALL, 2).apply {
            progressTintList = ColorStateList.valueOf(d.accent)
            progressBackgroundTintList = ColorStateList.valueOf(d.outline)
        }
        val row = d.line(bar, d.box(true))
        d.pad(row, 8, 2)
        val target = d.add(row, d.box(true), 0, AUTO, 1f)
        d.tap(target, Color.TRANSPARENT, 13, "Открыть плеер", app::fullPlayer)
        artwork = d.add(target, d.box(false), 36, 36)
        d.gap(target, 6)
        val info = d.add(target, d.box(false), 0, AUTO, 1f)
        title = d.line(info, d.title("", 15, d.text, 1))
        d.gap(info, 3)
        caption = d.line(info, d.title("", 13, d.muted, 1))
        d.add(row, d.action("back15", "Назад на 15 секунд", d.accent, Color.TRANSPARENT) {
            app.seekPlayback(player.position - 15_000L)
        }, 48, 48)
        primary = d.add(row, d.action("play", "Воспроизвести", d.buttonText, d.accent, app::togglePlayback), 48, 48)
        d.add(row, d.action("ahead30", "Вперёд на 30 секунд", d.accent, Color.TRANSPARENT) {
            app.seekPlayback(player.position + 30_000L)
        }, 48, 48)
        status = d.line(bar, d.label("", 14, d.error))
        status.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        status.setPadding(d.dp(18), 0, d.dp(18), d.dp(10))
    }

    fun large(body: LinearLayout) {
        val ep = player.episode ?: return
        val config = app.resources.configuration
        val available = config.screenWidthDp - 60
        val size = maxOf(84, minOf(available, 312, (config.screenHeightDp * 0.34f).roundToInt()))
        body.gravity = Gravity.CENTER_HORIZONTAL
        d.gap(body, 8)
        d.add(body, app.episodeArtwork(ep, shown = true), size, size)
        d.gap(body, 22)
        title = d.line(body, d.title(ep.title, 22, d.text, 4))
        title.gravity = Gravity.CENTER
        d.gap(body, 8)
        caption = d.line(body, d.label(ep.show, 16, d.muted))
        caption.gravity = Gravity.CENTER
        d.gap(body, 16)
        val slider = d.add(body, SeekBar(app), ALL, 48)
        seek = slider
        slider.contentDescription = "Позиция воспроизведения"
        slider.progressTintList = ColorStateList.valueOf(d.accent)
        slider.thumbTintList = ColorStateList.valueOf(d.accent)
        slider.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onStartTrackingTouch(bar: SeekBar) {
                dragging = true
            }

            override fun onProgressChanged(bar: SeekBar, ms: Int, user: Boolean) {
                if (user) {
                    elapsed.text = clock(ms)
                    if (!dragging) app.seekPlayback(ms.toLong()) // Keyboard or accessibility action.
                }
            }

            override fun onStopTrackingTouch(bar: SeekBar) {
                dragging = false
                app.seekPlayback(bar.progress.toLong())
            }
        })
        val time = d.line(body, d.box(true))
        d.pad(time, 14, 0)
        elapsed = d.add(time, d.label("0:00", 14, d.muted), 0, AUTO, 1f)
        length = d.add(time, d.label("", 14, d.muted), AUTO, AUTO)
        d.gap(body, 18)
        val controls = d.line(body, d.box(true))
        controls.gravity = Gravity.CENTER
        back = d.add(controls, d.action("back15", "Назад на 15 секунд", d.text, Color.TRANSPARENT) {
            app.seekPlayback(player.position - 15_000L)
        }, 60, 60)
        d.gap(controls, 18)
        primary = d.add(controls, d.action("play", "Воспроизвести", d.buttonText, d.accent, app::togglePlayback), 76, 76)
        d.gap(controls, 18)
        ahead = d.add(controls, d.action("ahead30", "Вперёд на 30 секунд", d.text, Color.TRANSPARENT) {
            app.seekPlayback(player.position + 30_000L)
        }, 60, 60)
        d.gap(body, 20)
        speed = d.add(body, d.label(speedText(player.speedTenths), 16, d.accent), 100, 48).apply {
            gravity = Gravity.CENTER
            d.tap(this, Color.TRANSPARENT, 12, "Скорость воспроизведения", ::selectSpeed)
        }
        status = d.line(body, d.label("", 15, d.muted))
        status.gravity = Gravity.CENTER
        status.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    }

    fun bind(structural: Boolean) {
        val button = primary ?: return
        val ep = player.episode
        mini?.visibility = if (ep == null) View.GONE else View.VISIBLE
        if (ep == null) return
        if (bound !== ep && mini != null) {
            title.text = ep.title
            artwork.removeAllViews()
            d.add(artwork, app.episodeArtwork(ep, shown = false), 36, 36)
            (artwork.parent as View).contentDescription = "Открыть плеер: " + ep.title
        }
        bound = ep
        if (structural) {
            button.set(glyph(player, app.playbackPending), action(player, app.playbackPending))
            speed?.apply {
                text = speedText(player.speedTenths)
                contentDescription = "Скорость воспроизведения: " + text
            }
            val note = player.error ?: if (player.loading || app.playbackPending) "Загрузка аудио…" else ""
            status.visibility = if (note.isEmpty()) View.GONE else View.VISIBLE
            status.setTextColor(if (player.error == null) d.muted else d.error)
            status.text = note
        }
        progress?.let { bar ->
            bar.isIndeterminate = player.loading || app.playbackPending
            bar.max = maxOf(1, player.duration)
            bar.progress = if (player.duration > 0) player.position else 0
            caption.text = app.getString(R.string.progress_line, clock(player.position), ep.show)
        }
        seek?.let { slider ->
            val waiting = player.loading || app.playbackPending
            slider.isEnabled = player.duration > 0 && !waiting
            back.isEnabled = !waiting
            ahead.isEnabled = !waiting
            back.alpha = if (waiting) 0.45f else 1f
            ahead.alpha = back.alpha
            if (!dragging) {
                slider.max = maxOf(1, player.duration)
                slider.progress = player.position
                elapsed.text = clock(player.position)
            }
            length.text = if (player.duration > 0) clock(player.duration) else "—:—"
        }
    }
}
