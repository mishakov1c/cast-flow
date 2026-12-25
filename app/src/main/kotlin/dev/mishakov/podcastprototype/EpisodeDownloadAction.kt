// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.text.TextUtils
import android.text.format.Formatter
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.Toast

/** Fixed slot on the episode page; the real transfer state always comes from EpisodeDownloads. */
internal class EpisodeDownloadAction(
    context: Context,
    private val d: Design,
    private val current: () -> TransferView,
    private val request: () -> Unit,
    private val cancel: () -> Unit
) : FrameLayout(context) {
    private val symbol = d.symbol("download", d.accent)
    private val ring = TransferRing(context, d)
    private var bound: TransferView? = null

    init {
        minimumWidth = d.dp(48)
        minimumHeight = d.dp(48)
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        for (child in listOf(symbol, ring)) {
            addView(child, LayoutParams(d.dp(32), d.dp(32), Gravity.CENTER))
            child.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        ring.visibility = GONE
        bind(current())
    }

    fun bind(status: TransferView) {
        val was = bound
        if (was == status) return
        bound = status
        val active = status.mode == TransferMode.DOWNLOADING || status.mode == TransferMode.QUEUED
        symbol.visibility = if (active) GONE else VISIBLE
        ring.visibility = if (active) VISIBLE else GONE
        if (active) ring.bind(status)
        val name = when (status.mode) {
            TransferMode.NONE -> "Скачать выпуск"
            TransferMode.QUEUED -> "В очереди. Отменить загрузку"
            TransferMode.DOWNLOADING -> {
                val amount = if (status.total > 0) "${percent(status)}%"
                    else Formatter.formatShortFileSize(context, status.bytes.coerceAtLeast(0L))
                "Скачивается: $amount. Отменить загрузку"
            }
            TransferMode.READY -> "Скачано"
            TransferMode.FAILED -> "Повторить загрузку. " + status.reason.orEmpty().ifBlank { DOWNLOAD_STOPPED }
        }
        if (!TextUtils.equals(contentDescription, name)) contentDescription = name
        // Touch/ripple changes only when the transfer mode changes, not on progress ticks.
        if (was?.mode != status.mode) {
            val ready = status.mode == TransferMode.READY
            background = when (status.mode) {
                TransferMode.NONE, TransferMode.FAILED -> d.compactSurface(d.tint)
                TransferMode.QUEUED, TransferMode.DOWNLOADING -> d.compactSurface(android.graphics.Color.TRANSPARENT)
                TransferMode.READY -> null
            }
            when (status.mode) {
                TransferMode.NONE -> symbol.set("download", "", d.accent)
                TransferMode.FAILED -> symbol.set("refresh", "", d.error)
                TransferMode.READY -> symbol.set("check", "", d.offlineInk)
                else -> Unit
            }
            if (ready) {
                // Informational marker only; unlike the Downloads shelf, it never deletes.
                setOnClickListener(null)
                isClickable = false
                isFocusable = false
            } else {
                isFocusable = true
                setOnClickListener {
                    // Recheck the actual transfer, not the potentially stale visual state.
                    when (current().mode) {
                        TransferMode.NONE, TransferMode.FAILED -> request()
                        TransferMode.QUEUED, TransferMode.DOWNLOADING -> cancel()
                        TransferMode.READY -> Unit
                    }
                    bind(current())
                }
            }
        }
        // A long press or accessibility exposes the reason without enlarging the row.
        tooltipText = when (status.mode) {
            TransferMode.READY -> null
            TransferMode.DOWNLOADING, TransferMode.QUEUED -> "Отменить загрузку"
            else -> name
        }
        if (status.mode == TransferMode.FAILED && was != null && was.mode != TransferMode.FAILED) {
            Toast.makeText(context, status.reason.orEmpty().ifBlank { DOWNLOAD_STOPPED }, Toast.LENGTH_LONG).show()
        }
    }

    override fun getAccessibilityClassName(): CharSequence =
        if (isClickable) "android.widget.Button" else "android.widget.TextView"

    private class TransferRing(context: Context, private val d: Design) : View(context) {
        private var state = TransferView(TransferMode.QUEUED)
        private val pen = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            strokeCap = Paint.Cap.ROUND
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }

        fun bind(status: TransferView) {
            state = status
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val cx = width / 2f
            val cy = height / 2f
            val radius = minOf(cx, cy) - d.dp(1)
            pen.style = Paint.Style.STROKE
            pen.strokeWidth = d.dp(2).toFloat()
            pen.color = d.outline
            canvas.drawCircle(cx, cy, radius, pen)
            pen.color = d.accent
            val fraction = if (state.total > 0) percent(state) / 100f else 0f
            // An unknown or queued transfer must never imply a percentage.
            canvas.drawArc(cx - radius, cy - radius, cx + radius, cy + radius,
                -90f, if (state.total > 0) fraction * 360f else 75f, false, pen)
            val label = when {
                state.mode == TransferMode.QUEUED -> "…"
                state.total > 0 -> "${percent(state)}%"
                else -> compactBytes(state.bytes.coerceAtLeast(0L))
            }
            pen.style = Paint.Style.FILL
            pen.textSize = d.dp(11).toFloat()
            val available = 2 * radius - d.dp(5)
            if (pen.measureText(label) > available) pen.textSize *= available / pen.measureText(label)
            canvas.drawText(label, cx, cy - (pen.ascent() + pen.descent()) / 2f, pen)
        }
    }

    companion object {
        internal fun percent(status: TransferView): Int =
            if (status.total <= 0L) 0 else ((status.bytes.toDouble() / status.total) * 100).toInt().coerceIn(0, 100)

        internal fun compactBytes(bytes: Long): String = when {
            bytes < 1024L -> "${bytes}Б"
            bytes < 1024L * 1024 -> "${bytes / 1024}К"
            else -> "${bytes / (1024 * 1024)}М"
        }
    }
}
