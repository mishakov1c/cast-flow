// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype

import android.animation.ValueAnimator
import android.graphics.Color
import android.graphics.Rect
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.TextView
import dev.mishakov.podcastprototype.Design.Companion.ALL
import dev.mishakov.podcastprototype.Design.Companion.AUTO

/** Both states occupy the same header slot. Only the clip and the lens move. */
internal class SubscriptionSearch(
    app: MainActivity,
    d: Design,
    private val heading: TextView,
    private val input: EditText,
    initiallyOpen: Boolean,
    private val onOpenChanged: (Boolean) -> Unit
) {
    val host = FrameLayout(app)
    private val row = d.box(true)
    private val lens = d.action("search", "Поиск в подписках", d.accent, Color.TRANSPARENT, ::open)
    private val close = d.action("close", "Закрыть поиск", d.muted, Color.TRANSPARENT) { collapse() }
    private val surface = d.rounded(d.card, 15)
    private val keyboard = app.getSystemService(InputMethodManager::class.java)
    private var opened = initiallyOpen
    private var fraction = if (opened) 1f else 0f
    private val animator = ValueAnimator().apply {
        duration = 320
        addUpdateListener { draw(it.animatedValue as Float) }
    }

    init {
        host.addView(heading, FrameLayout.LayoutParams(ALL, AUTO, Gravity.CENTER_VERTICAL).apply {
            marginEnd = d.dp(48)
        })
        host.addView(row, FrameLayout.LayoutParams(ALL, AUTO, Gravity.CENTER_VERTICAL))
        row.background = surface
        d.add(row, lens, 48, 48)
        input.background = null
        input.setPadding(0, 0, 0, 0)
        input.imeOptions = input.imeOptions or EditorInfo.IME_ACTION_SEARCH
        input.setOnEditorActionListener { _, action, _ ->
            if (action != EditorInfo.IME_ACTION_SEARCH) false
            else {
                keyboard?.hideSoftInputFromWindow(input.windowToken, 0)
                true
            }
        }
        d.add(row, input, 0, AUTO, 1f)
        d.add(row, close, 48, 48)
        row.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> draw(fraction) }
        draw(fraction)
    }

    private fun draw(value: Float) {
        fraction = value
        val dx = ((row.width - lens.width).coerceAtLeast(0) * (1f - value)).toInt()
        val rtl = row.layoutDirection == View.LAYOUT_DIRECTION_RTL
        lens.translationX = (if (rtl) -dx else dx).toFloat()
        row.clipBounds = if (rtl) Rect(0, 0, row.width - dx, row.height)
                         else Rect(dx, 0, row.width, row.height)
        surface.alpha = (value * 255).toInt()
        heading.alpha = (1f - 2f * value).coerceAtLeast(0f)
        heading.visibility = if (heading.alpha == 0f) View.INVISIBLE else View.VISIBLE
        val visibility = if (opened || value > 0f) View.VISIBLE else View.INVISIBLE
        input.visibility = visibility
        close.visibility = visibility
        input.alpha = (2f * value - 1f).coerceAtLeast(0f)
        close.alpha = input.alpha
    }

    private fun transition(open: Boolean) {
        animator.cancel()
        opened = open
        onOpenChanged(open)
        draw(fraction)
        animator.setFloatValues(fraction, if (open) 1f else 0f)
        animator.start()
    }

    private fun open() {
        if (!opened) transition(true)
        input.requestFocus()
        input.post {
            if (opened && input.isAttachedToWindow && input.hasFocus())
                keyboard?.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    fun collapse(): Boolean {
        if (!opened) return false
        keyboard?.hideSoftInputFromWindow(input.windowToken, 0)
        input.clearFocus()
        if (input.text.isNotEmpty()) input.text.clear()
        transition(false)
        lens.requestFocus()
        return true
    }
}