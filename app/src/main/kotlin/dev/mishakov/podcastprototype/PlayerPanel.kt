// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype

import android.app.Dialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import dev.mishakov.podcastprototype.Design.Companion.ALL
import dev.mishakov.podcastprototype.Design.Companion.AUTO
import java.util.Locale
import kotlin.math.roundToInt

/** ScrollView measures the minimum first, then offers the full viewport if it fits.
 * Keep controls at their natural text size and spend spare space on a square cover. */
internal class PlayerLayout(context: Context, private val d: Design, private val cover: Design.Artwork) :
    LinearLayout(context) {
    constructor(context: Context) : this(context, Design(context), Design.Artwork(context))

    val controls = d.box(false)
    private val sideBySide = resources.configuration.let {
        it.screenWidthDp >= 520 && it.screenWidthDp > it.screenHeightDp
    }

    init {
        orientation = if (sideBySide) HORIZONTAL else VERTICAL
        gravity = Gravity.CENTER
        val narrow = resources.configuration.screenWidthDp <= 350
        d.pad(this, if (narrow) 16 else 22, if (sideBySide) 4 else 10)
        cover.cornerRadiusPx = d.dp(16).toFloat()
        d.add(this, cover, 84, 84)
        d.gap(this, if (sideBySide) 20 else 16)
        if (sideBySide) d.add(this, controls, 0, AUTO, 1f) else d.line(this, controls)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight
        val limit = if (sideBySide) (width * 0.36f).roundToInt() else (width * 0.94f).roundToInt()
        val edge = limit.coerceIn(d.dp(84), d.dp(400))
        val params = cover.layoutParams
        params.width = if (sideBySide) minOf(edge, d.dp(210)) else d.dp(84)
        params.height = params.width
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        if (MeasureSpec.getMode(heightMeasureSpec) != MeasureSpec.EXACTLY) return
        val room = measuredHeight - paddingTop - paddingBottom
        val free = if (sideBySide) room else room - controls.measuredHeight - d.dp(16)
        val size = free.coerceIn(d.dp(84), edge)
        if (size != params.width) {
            params.width = size
            params.height = size
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        }
    }
}

class PlayerPanel(private val app: MainActivity, private val d: Design) {
    companion object {
        // Preparation is still the Play/Pause toggle: pressing it again cancels the
        // pending start or decoder load. Never introduce a transient Stop glyph.
        fun glyph(p: Playback, pending: Boolean = false): String = when {
            p.loading || pending || p.playing -> "pause"
            else -> "play"
        }

        fun action(p: Playback, pending: Boolean = false): String = when {
            p.loading || pending -> "Отменить запуск воспроизведения"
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
    private var speedTarget: View? = null

    private fun speedText(value: Int) = (value / 10).toString() + "," + (value % 10) + "×"

    private fun selectSpeed() {
        val dialog = Dialog(app)
        val content = d.box(false)
        content.background = d.rounded(d.card, 20)
        d.pad(content, 16, 16)
        val head = d.line(content, d.box(true))
        d.add(head, d.label("Скорость воспроизведения", 18, d.text, true), 0, AUTO, 1f)
        d.add(head, d.action("down", "Закрыть", d.muted, Color.TRANSPARENT, dialog::dismiss), 48, 48)
        val row = d.line(content, d.box(true))
        row.background = d.rounded(d.tint, 16)
        val minus = d.add(row, d.label("−", 24, d.accent), 56, AUTO)
        val value = d.add(row, d.label("", 20, d.text, true), 0, AUTO, 1f)
        val plus = d.add(row, d.label("+", 24, d.accent), 56, AUTO)
        listOf(minus, value, plus).forEach { it.gravity = Gravity.CENTER }
        value.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        val presets = mutableMapOf<Int, TextView>()
        fun select(n: Int) {
            player.setSpeed(n)
            val current = player.speedTenths
            value.text = speedText(current)
            minus.isEnabled = current > 10
            plus.isEnabled = current < 25
            listOf(minus, plus).forEach { it.alpha = if (it.isEnabled) 1f else 0.35f }
            presets.forEach { (rate, label) ->
                label.isSelected = current == rate
                label.setTextColor(if (label.isSelected) d.buttonText else d.text)
                label.background = d.rounded(if (label.isSelected) d.accent else d.tint, 12)
            }
        }
        d.tap(minus, Color.TRANSPARENT, 12, "Медленнее") { select(player.speedTenths - 1) }
        d.tap(plus, Color.TRANSPARENT, 12, "Быстрее") { select(player.speedTenths + 1) }
        val config = app.resources.configuration
        val columns = when {
            config.screenWidthDp / config.fontScale >= 312 -> 5
            config.screenWidthDp / config.fontScale >= 200 -> 3
            else -> 2
        }
        listOf(10, 12, 15, 20, 25).chunked(columns).forEach { group ->
            d.gap(content, 10)
            val choices = d.line(content, d.box(true))
            group.forEachIndexed { index, n ->
                if (index > 0) d.gap(choices, 4)
                val label = d.add(choices, d.label(speedText(n), 14, d.text, true), 0, AUTO, 1f)
                label.gravity = Gravity.CENTER
                d.tap(label, d.tint, 12, null) { select(n) }
                presets[n] = label
            }
        }
        select(player.speedTenths)
        d.gap(content, 16)
        d.line(content, d.cta("Готово", dialog::dismiss))
        dialog.setContentView(ScrollView(app).apply { addView(content) })
        dialog.window?.apply {
            setBackgroundDrawableResource(android.R.color.transparent)
            setGravity(Gravity.BOTTOM)
        }
        app.showPlayerSheet(dialog)
        dialog.window?.setLayout(ALL, AUTO)
    }

    private fun chip(row: LinearLayout, icon: String, label: String, description: String, action: () -> Unit): TextView {
        val isSpeed = icon == "speed"
        val ink = if (isSpeed) d.accent else d.text
        val target = d.add(row, d.box(true), AUTO, AUTO)
        target.gravity = Gravity.CENTER
        d.tap(target, Color.TRANSPARENT, 12, description, action)
        if (isSpeed) speedTarget = target
        val pill = d.add(target, d.box(true), AUTO, AUTO)
        pill.background = d.rounded(d.tint, 11)
        pill.minimumHeight = d.dp(34)
        d.pad(pill, 14, 4)
        d.add(pill, d.symbol(icon, ink), 18, 18)
        d.gap(pill, 5)
        return d.add(pill, d.label(label, if (isSpeed) 15 else 14, ink, true), AUTO, AUTO)
    }

    fun small(shell: LinearLayout) {
        val bar = d.line(shell, d.box(false))
        mini = bar
        val radius = d.dp(20).toFloat()
        bar.background = d.rounded(d.panel, 0).apply {
            cornerRadii = floatArrayOf(radius, radius, radius, radius, 0f, 0f, 0f, 0f)
        }
        (bar.layoutParams as LinearLayout.LayoutParams).bottomMargin = d.dp(6)
        bar.setPadding(0, d.dp(2), 0, 0)
        progress = d.add(bar, ProgressBar(app, null, android.R.attr.progressBarStyleHorizontal), ALL, 2).apply {
            (layoutParams as LinearLayout.LayoutParams).setMargins(d.dp(18), 0, d.dp(18), 0)
            progressTintList = ColorStateList.valueOf(d.accent)
            progressBackgroundTintList = ColorStateList.valueOf(d.outline)
        }
        val row = d.line(bar, d.box(true))
        d.pad(row, 8, 4)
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
        primary = d.add(row, d.compactAction("play", "Воспроизвести", d.buttonText, d.accent, app::togglePlayback), 48, 48)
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
        val short = config.screenHeightDp < 440
        title = d.line(body, d.title(ep.title, if (short) 18 else 23, d.text, if (short) 2 else 3))
        d.gap(body, if (short) 3 else 5)
        caption = d.line(body, d.label(ep.show, if (short) 14 else 15, d.muted)).apply {
            maxLines = if (short) 1 else 2
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        val slider = d.add(body, SeekBar(app), ALL, 48)
        seek = slider
        slider.contentDescription = "Позиция воспроизведения"
        slider.progressTintList = ColorStateList.valueOf(d.accent)
        slider.progressBackgroundTintList = ColorStateList.valueOf(d.outline)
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
        elapsed = d.add(time, d.label("0:00", 13, d.text, true), 0, AUTO, 1f)
        length = d.add(time, d.label("", 13, d.muted), AUTO, AUTO)
        d.gap(body, if (short) 3 else 10)
        val controls = d.line(body, d.box(true))
        controls.gravity = Gravity.CENTER
        back = d.add(controls, d.action("back15", "Назад на 15 секунд", d.text, Color.TRANSPARENT) {
            app.seekPlayback(player.position - 15_000L)
        }, 56, 56)
        val diameter = if (short) 56 else 74
        val spacing = if (config.screenWidthDp <= 350) 24 else 30
        d.gap(controls, spacing)
        primary = d.add(controls, d.action("play", "Воспроизвести", d.buttonText, d.accent, app::togglePlayback), diameter, diameter)
        d.gap(controls, spacing)
        ahead = d.add(controls, d.action("ahead30", "Вперёд на 30 секунд", d.text, Color.TRANSPARENT) {
            app.seekPlayback(player.position + 30_000L)
        }, 56, 56)
        d.gap(body, if (short) 3 else 12)
        val horizontal = config.fontScale <= 1.5f && config.screenWidthDp >= 310
        val tools = d.line(body, d.box(horizontal))
        tools.gravity = Gravity.CENTER
        speed = chip(tools, "speed", speedText(player.speedTenths), "Скорость воспроизведения", ::selectSpeed)
        if (horizontal) d.gap(tools, 14)
        chip(tools, "description", "Описание", "Описание выпуска") { app.describe(ep) }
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
        val waiting = player.loading || app.playbackPending
        if (structural) {
            button.set(glyph(player, app.playbackPending), action(player, app.playbackPending))
            speed?.apply {
                text = speedText(player.speedTenths)
                speedTarget?.contentDescription = "Скорость воспроизведения: " + text
            }
            // A transient service/decoder wait must not add a row to the mini player.
            val note = player.error ?: if (mini == null && waiting) "Загрузка аудио…" else ""
            status.visibility = if (note.isEmpty()) View.GONE else View.VISIBLE
            status.setTextColor(if (player.error == null) d.muted else d.error)
            status.text = note
        }
        progress?.let { bar ->
            bar.isIndeterminate = waiting
            bar.max = maxOf(1, player.duration)
            bar.progress = if (player.duration > 0) player.position else 0
            // The thin indeterminate progress line already communicates preparation.
            // Keep the elapsed time and show name in place instead of flashing another
            // caption on short waits (including a resume from a downloaded episode).
            val line = app.getString(R.string.progress_line, clock(player.position), ep.show)
            if (!android.text.TextUtils.equals(caption.text, line)) caption.text = line
        }
        seek?.let { slider ->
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
