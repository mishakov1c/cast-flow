// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype

import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.roundToInt

/** Shared native controls, palette and original vector artwork. */
class Design(private val context: Context) {
    companion object {
        const val ALL = ViewGroup.LayoutParams.MATCH_PARENT
        const val AUTO = ViewGroup.LayoutParams.WRAP_CONTENT
    }

    private val density = context.resources.displayMetrics.density
    val dark = (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
        Configuration.UI_MODE_NIGHT_YES
    val bg = context.getColor(R.color.background)
    val accent = context.getColor(R.color.accent)
    val card = if (dark) 0xFF20202B.toInt() else Color.WHITE
    val panel = if (dark) 0xFF282735.toInt() else 0xFFF1EEFA.toInt()
    val text = if (dark) 0xFFF6F4FC.toInt() else 0xFF1E1C2A.toInt()
    val muted = if (dark) 0xFFB8B8CC.toInt() else 0xFF615F74.toInt()
    // Strongly subdued but >= 4.5:1 against both list backgrounds.
    val listenedInk = if (dark) 0xFF7D7C8E.toInt() else 0xFF716F7F.toInt()
    val tint = if (dark) 0xFF363053.toInt() else 0xFFEBE7FF.toInt()
    val buttonText = if (dark) 0xFF25195C.toInt() else Color.WHITE
    val outline = if (dark) 0xFF403E4D.toInt() else 0xFFDEDBEA.toInt()
    val downloadInk = if (dark) 0xFFFF965F.toInt() else 0xFFB44207.toInt()
    val offlineInk = if (dark) 0xFF59D5A3.toInt() else 0xFF00734C.toInt()
    val error = if (dark) 0xFFFFAAA7.toInt() else 0xFFAA2E36.toInt()

    fun dp(value: Int) = if (value < 0) value else (density * value).roundToInt()

    fun box(horizontal: Boolean) = LinearLayout(context).apply {
        orientation = if (horizontal) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        gravity = if (horizontal) Gravity.CENTER_VERTICAL else Gravity.START
    }

    fun <T : View> add(parent: LinearLayout, view: T, width: Int, height: Int, weight: Float = 0f): T {
        parent.addView(view, LinearLayout.LayoutParams(dp(width), dp(height), weight))
        return view
    }

    fun <T : View> line(parent: LinearLayout, view: T) = add(parent, view, ALL, AUTO)

    fun gap(parent: LinearLayout, size: Int) {
        val horizontal = parent.orientation == LinearLayout.HORIZONTAL
        add(parent, View(context), if (horizontal) size else 1, if (horizontal) 1 else size)
    }

    fun pad(view: View, x: Int, y: Int) = view.setPadding(dp(x), dp(y), dp(x), dp(y))

    fun label(value: String, sp: Int, color: Int, bold: Boolean = false) = TextView(context).apply {
        text = value
        textSize = sp.toFloat()
        setTextColor(color)
        includeFontPadding = false
        setLineSpacing(dp(2).toFloat(), 1f)
        typeface = Typeface.create(if (bold) "sans-serif-medium" else "sans-serif", Typeface.NORMAL)
    }

    fun title(value: String, sp: Int, color: Int, lines: Int) = label(value, sp, color, true).apply {
        maxLines = lines
        ellipsize = TextUtils.TruncateAt.END
    }

    fun rounded(fill: Int, radius: Int) = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = dp(radius).toFloat()
    }

    fun tap(view: View, fill: Int, radius: Int, description: String?, action: () -> Unit) {
        val ripple = ColorStateList.valueOf(if (dark) 0x25FFFFFF else 0x170F0F21)
        view.background = RippleDrawable(ripple, rounded(fill, radius), rounded(Color.WHITE, radius))
        view.isFocusable = true
        view.minimumHeight = dp(48)
        if (description != null) view.contentDescription = description
        view.setOnClickListener { action() }
    }

    fun cta(label: String, action: () -> Unit) =
        Button(context, null, android.R.attr.borderlessButtonStyle).apply {
            setAllCaps(false)
            text = label
            textSize = 16f
            setTextColor(buttonText)
            transformationMethod = null
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            stateListAnimator = null
            minHeight = dp(52)
            gravity = Gravity.CENTER
            pad(this, 14, 14)
            tap(this, accent, 17, null, action)
        }

    /** A 32dp visible surface inside a distinct, at least 48dp touch target. */
    internal fun compactSurface(fill: Int, left: Int = 8, right: Int = 8,
                                vertical: Int = 8): InsetDrawable {
        val ripple = ColorStateList.valueOf(if (dark) 0x25FFFFFF else 0x170F0F21)
        val surface = RippleDrawable(ripple, rounded(fill, 16), rounded(Color.WHITE, 16))
        return InsetDrawable(surface, dp(left), dp(vertical), dp(right), dp(vertical))
    }

    internal fun compactAction(glyph: String, name: String, ink: Int, fill: Int, click: () -> Unit) =
        symbol(glyph, ink).apply {
            glyphDp = 22
            background = compactSurface(fill)
            minimumWidth = dp(48)
            minimumHeight = dp(48)
            isFocusable = true
            contentDescription = name
            setOnClickListener { click() }
        }

    internal fun compactPlay(label: String, action: () -> Unit) =
        cta(label, action).apply {
            background = compactSurface(accent, left = 0)
            minimumWidth = dp(48)
            minHeight = dp(48)
            includeFontPadding = false
            // Keep text at the existing 16sp; allow the accessible font to remain legible.
            setPadding(dp(8), 0, dp(16), 0)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }

    fun symbol(name: String, ink: Int) = Symbol(context, name, ink)

    fun action(glyph: String, name: String, ink: Int, fill: Int, click: () -> Unit) =
        symbol(glyph, ink).also { tap(it, fill, 50, name, click) }

    class Symbol(context: Context, private var glyph: String, color: Int) : View(context) {
        constructor(context: Context) : this(context, "play", context.getColor(R.color.accent))

        private val pen = Paint(Paint.ANTI_ALIAS_FLAG).also {
            it.color = color
            it.strokeCap = Paint.Cap.ROUND
            it.strokeJoin = Paint.Join.ROUND
        }
        private val path = Path()
        internal var glyphDp: Int? = null

        fun set(name: String, description: String, ink: Int = pen.color) {
            if (pen.color != ink) {
                pen.color = ink
                invalidate()
            }
            if (name != glyph) {
                glyph = name
                invalidate()
            }
            if (!TextUtils.equals(contentDescription, description)) contentDescription = description
        }

        override fun getAccessibilityClassName(): CharSequence =
            if (isClickable) "android.widget.Button" else super.getAccessibilityClassName()

        override fun onDraw(canvas: Canvas) {
            val size = minOf(width, height).toFloat()
            val density = resources.displayMetrics.density
            val icon = glyphDp?.let { it * density } ?: when (glyph) {
                "back15", "ahead30" -> 34f * density
                "add" -> 24f * density
                else -> maxOf(density * 23f, size * 0.53f)
            }
            val scale = minOf(size, icon) / 24f
            canvas.save()
            canvas.translate(width / 2f - scale * 12f, height / 2f - scale * 12f)
            canvas.scale(scale, scale)
            pen.strokeWidth = 1.95f
            pen.style = Paint.Style.STROKE
            path.rewind()
            when (glyph) {
                "search" -> {
                    canvas.drawCircle(10.5f, 10.5f, 7f, pen)
                    canvas.drawLine(15.5f, 15.5f, 21f, 21f, pen)
                }
                "close" -> {
                    canvas.drawLine(6f, 6f, 18f, 18f, pen)
                    canvas.drawLine(6f, 18f, 18f, 6f, pen)
                }
                "add" -> {
                    canvas.drawLine(4f, 12f, 20f, 12f, pen)
                    canvas.drawLine(12f, 4f, 12f, 20f, pen)
                }
                "back" -> {
                    canvas.drawLine(4f, 12f, 20f, 12f, pen)
                    path.moveTo(11f, 5f)
                    path.lineTo(4f, 12f)
                    path.lineTo(11f, 19f)
                }
                "left", "right" -> {
                    path.moveTo(9f, 6f)
                    path.lineTo(15f, 12f)
                    path.lineTo(9f, 18f)
                }
                "down" -> {
                    path.moveTo(5f, 9f)
                    path.lineTo(12f, 16f)
                    path.lineTo(19f, 9f)
                }
                "reorder" -> {
                    canvas.drawLine(5f, 7f, 19f, 7f, pen)
                    canvas.drawLine(5f, 12f, 19f, 12f, pen)
                    canvas.drawLine(5f, 17f, 19f, 17f, pen)
                }
                "ascending", "descending" -> {
                    val ascending = glyph == "ascending"
                    for (i in 0..2) {
                        val y = 6f + i * 6f
                        canvas.drawLine(2f, y, 6f + 3f * (if (ascending) i else 2 - i), y, pen)
                    }
                    val tip = if (ascending) 4f else 20f
                    val wing = if (ascending) 8f else 16f
                    canvas.drawLine(18f, 4f, 18f, 20f, pen)
                    path.moveTo(14f, wing)
                    path.lineTo(18f, tip)
                    path.lineTo(22f, wing)
                }
                "trash" -> {
                    path.moveTo(4f, 6f)
                    path.lineTo(20f, 6f)
                    path.moveTo(9f, 3f)
                    path.lineTo(15f, 3f)
                    path.moveTo(6f, 6f)
                    path.lineTo(7f, 21f)
                    path.lineTo(17f, 21f)
                    path.lineTo(18f, 6f)
                    for (x in listOf(10f, 14f)) canvas.drawLine(x, 10f, x, 17f, pen)
                }
                "available", "saved" -> {
                    val saved = glyph == "saved"
                    val x = if (saved) 10f else 12f
                    path.moveTo(x, 2f)
                    path.lineTo(x, 15f)
                    path.moveTo(x - 6f, 9f)
                    path.lineTo(x, 15f)
                    path.lineTo(x + 6f, 9f)
                    canvas.drawLine(x - 8f, 20f, if (saved) 10f else 20f, 20f, pen)
                    if (saved) {
                        pen.strokeWidth = 2.5f
                        path.moveTo(14f, 18f)
                        path.lineTo(17f, 21f)
                        path.lineTo(22f, 15f)
                    }
                }
                "share" -> {
                    canvas.drawLine(6f, 11f, 16f, 6f, pen)
                    canvas.drawLine(6f, 13f, 16f, 18f, pen)
                    pen.style = Paint.Style.FILL
                    canvas.drawCircle(5f, 12f, 3f, pen)
                    canvas.drawCircle(18f, 5f, 3f, pen)
                    canvas.drawCircle(18f, 19f, 3f, pen)
                }
                "more" -> {
                    pen.style = Paint.Style.FILL
                    repeat(3) { canvas.drawCircle(5f + it * 7f, 12f, 1.8f, pen) }
                }
                "refresh" -> {
                    canvas.drawArc(3f, 3f, 21f, 21f, -9f, 325f, false, pen)
                    path.moveTo(13f, 6f)
                    path.lineTo(19f, 6f)
                    path.lineTo(19f, 0.95f)
                }
                "subscriptions" -> {
                    canvas.drawRoundRect(3f, 8f, 21f, 21f, 3f, 3f, pen)
                    canvas.drawLine(6f, 4f, 18f, 4f, pen)
                    canvas.drawLine(8f, 14f, 8f, 15f, pen)
                    canvas.drawLine(12f, 12f, 12f, 17f, pen)
                    canvas.drawLine(16f, 14f, 16f, 15f, pen)
                }
                "feed" -> repeat(3) { i ->
                    val y = 5f + 7f * i
                    canvas.drawLine(4f, y, 5f, y, pen)
                    canvas.drawLine(10f, y, if (i == 2) 16f else 21f, y, pen)
                }
                "speed" -> {
                    canvas.drawArc(3f, 4f, 21f, 22f, 150f, 240f, false, pen)
                    canvas.drawLine(4.2f, 17.5f, 19.8f, 17.5f, pen)
                    canvas.drawLine(12f, 14f, 17f, 8f, pen)
                    canvas.drawCircle(12f, 14f, 1f, pen)
                }
                "description" -> repeat(3) { i ->
                    val y = 6f + i * 6f
                    canvas.drawLine(4f, y, if (i == 2) 15f else 20f, y, pen)
                }
                "check" -> {
                    pen.strokeWidth = 2.5f
                    path.moveTo(5f, 12f)
                    path.lineTo(10f, 17f)
                    path.lineTo(19f, 7f)
                }
                "downloaded" -> {
                    canvas.drawCircle(12f, 12f, 9.4f, pen)
                    path.moveTo(8f, 12f)
                    path.lineTo(11f, 15f)
                    path.lineTo(16f, 9f)
                }
                "download" -> {
                    path.moveTo(12f, 3f)
                    path.lineTo(12f, 15f)
                    path.moveTo(7f, 10f)
                    path.lineTo(12f, 15f)
                    path.lineTo(17f, 10f)
                    path.moveTo(4f, 17f)
                    path.lineTo(4f, 21f)
                    path.lineTo(20f, 21f)
                    path.lineTo(20f, 17f)
                }
                "info" -> {
                    canvas.drawCircle(12f, 12f, 9f, pen)
                    canvas.drawLine(12f, 11f, 12f, 17f, pen)
                    canvas.drawPoint(12f, 7.5f, pen)
                }
                "pause" -> {
                    pen.style = Paint.Style.FILL
                    canvas.drawRoundRect(5f, 4f, 10f, 20f, 1.5f, 1.5f, pen)
                    canvas.drawRoundRect(14f, 4f, 19f, 20f, 1.5f, 1.5f, pen)
                }
                "stop" -> {
                    pen.style = Paint.Style.FILL
                    canvas.drawRoundRect(5f, 5f, 19f, 19f, 2f, 2f, pen)
                }
                "play" -> {
                    pen.style = Paint.Style.FILL
                    path.moveTo(6f, 4.7f)
                    path.quadTo(6f, 2.1f, 8.4f, 3.55f)
                    path.lineTo(20f, 10.55f)
                    path.quadTo(22.4f, 12f, 20f, 13.45f)
                    path.lineTo(8.4f, 20.45f)
                    path.quadTo(6f, 21.9f, 6f, 19.3f)
                    path.close()
                }
                "back15", "ahead30" -> {
                    val back = glyph == "back15"
                    pen.strokeWidth = 1.55f
                    canvas.save()
                    if (!back) canvas.scale(-1f, 1f, 12f, 12f)
                    canvas.drawArc(3f, 4f, 21f, 22f, -90f, 305f, false, pen)
                    path.moveTo(15f, 1f)
                    path.lineTo(12f, 4f)
                    path.lineTo(15f, 7f)
                    canvas.drawPath(path, pen)
                    path.rewind()
                    canvas.restore()
                    pen.style = Paint.Style.FILL
                    pen.typeface = Typeface.DEFAULT_BOLD
                    pen.textSize = 8f
                    pen.textAlign = Paint.Align.CENTER
                    canvas.drawText(if (back) "15" else "30", 12f, 16f, pen)
                }
            }
            canvas.drawPath(path, pen)
            canvas.restore()
        }
    }

    /** Stable local placeholder; binding a thumbnail never changes the layout. */
    class Artwork(context: Context, key: String?, private val banner: Boolean) : View(context) {
        constructor(context: Context) : this(context, null, false)

        private companion object {
            val palettes = arrayOf(
                intArrayOf(0xFF4934B8.toInt(), 0xFF8662EA.toInt(), 0xFFA8F4D7.toInt()),
                intArrayOf(0xFF075264.toInt(), 0xFF159781.toInt(), 0xFFD8FC94.toInt()),
                intArrayOf(0xFFA32D4A.toInt(), 0xFFE7724D.toInt(), 0xFFFFE997.toInt()),
                intArrayOf(0xFF233F8B.toInt(), 0xFF407EDE.toInt(), 0xFFFFB395.toInt()),
                intArrayOf(0xFF70309C.toInt(), 0xFFCC6190.toInt(), 0xFFFDE293.toInt())
            )
            val heights = floatArrayOf(0.08f, 0.23f, 0.47f, 0.29f, 0.59f, 0.16f, 0.33f, 0.13f, 0.06f)
        }

        internal var cornerRadiusPx: Float? = null
        private val seed = key?.hashCode() ?: 0
        private val colors = palettes[Math.floorMod(seed, palettes.size)]
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val imagePaint = Paint(Paint.FILTER_BITMAP_FLAG)
        private val imageRect = RectF()
        private val clip = Path()
        private var shader: Shader? = null
        internal var thumbnail: Bitmap? = null
            private set

        init {
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }

        internal fun display(bitmap: Bitmap?) {
            if (thumbnail === bitmap) return
            thumbnail = bitmap
            invalidate()
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            shader = LinearGradient(0f, h.toFloat(), w.toFloat(), 0f, colors[0], colors[1], Shader.TileMode.CLAMP)
            clip.rewind()
            val radius = cornerRadiusPx ?: (minOf(w, h) * 0.19f)
            clip.addRoundRect(0f, 0f, w.toFloat(), h.toFloat(), radius, radius, Path.Direction.CW)
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            val s = minOf(w, h)
            canvas.save()
            canvas.clipPath(clip)
            thumbnail?.let { image ->
                val scale = maxOf(w / image.width, h / image.height)
                val left = (w - image.width * scale) / 2
                val top = (h - image.height * scale) / 2
                imageRect.set(left, top, w - left, h - top)
                canvas.drawColor(colors[0])
                canvas.drawBitmap(image, null, imageRect, imagePaint)
                canvas.restore()
                return
            }
            paint.style = Paint.Style.FILL
            paint.shader = shader
            canvas.drawRect(0f, 0f, w, h, paint)
            paint.shader = null
            paint.color = 0x20FFFFFF
            canvas.drawCircle(0.96f * w, 0.14f * h, 0.59f * s, paint)
            paint.color = 0x210E1245
            canvas.drawCircle(0.06f * w, 0.93f * h, 0.53f * s, paint)
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 0.009f * s
            paint.color = 0x4DFFFFFF
            repeat(4) { canvas.drawCircle(0.03f * w, 1.19f * h, (0.52f + it * 0.11f) * s, paint) }
            if (banner) {
                canvas.drawCircle(w * 0.87f, h * 0.63f, 0.24f * s, paint)
                canvas.drawCircle(w * 0.87f, h * 0.63f, 0.38f * s, paint)
            }
            paint.strokeCap = Paint.Cap.ROUND
            val n = if (banner) 13 else 7
            repeat(n) { i ->
                val x = w * 0.5f + (i - n / 2) * s * 0.097f
                var bar = heights[Math.floorMod(seed + i + (if (banner) 3 else 0), heights.size)]
                if (banner && (i < 2 || i > 10)) bar *= 0.48f
                paint.color = if (i == n / 2 + 1) colors[2] else Color.WHITE
                paint.strokeWidth = 0.054f * s
                canvas.drawLine(x, (h - bar * s) * 0.5f, x, (h + bar * s) * 0.5f, paint)
            }
            paint.style = Paint.Style.FILL
            paint.color = colors[2]
            canvas.drawCircle(0.79f * w, 0.17f * h, 0.043f * s, paint)
            canvas.restore()
        }
    }
}
