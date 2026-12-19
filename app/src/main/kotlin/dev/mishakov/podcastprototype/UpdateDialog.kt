// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype

import android.app.Activity
import android.app.Dialog
import android.graphics.Color
import android.graphics.drawable.InsetDrawable
import android.view.Gravity
import android.view.Window
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import dev.mishakov.podcastprototype.Design.Companion.AUTO
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Future
import java.util.concurrent.RejectedExecutionException

internal class UpdateDialog(
    private val activity: Activity,
    private val version: String,
    private val executor: ExecutorService,
    private val check: (String) -> UpdateCheck.Result,
    private val download: (UpdateCheck.Apk, (Int) -> Unit) -> File,
    closed: (UpdateDialog) -> Unit,
) {
    private val preferences = UpdatePreferences(activity)
    private val includeBeta = preferences.includeBeta
    private var job: Future<*>? = null
    private var generation = 0
    private var external = 0
    private var ready: Pair<UpdateCheck.Apk, File>? = null
    private val d = Design(activity)
    private val dialog = Dialog(activity)
    private val symbol = d.symbol("info", d.accent)
    private val messageView = d.label("", 18, d.text, true)
    private val width = (activity.resources.configuration.screenWidthDp - 40).coerceIn(1, 420)
    private val actions = d.box(true)
    private val button = d.cta("") {}
    private val negative = d.cta("Закрыть", dialog::dismiss)

    init {
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setTitle("Обновление Castflow")
        val card = d.box(false)
        card.background = d.rounded(d.card, 24).apply { setStroke(d.dp(1), d.outline) }
        d.pad(card, 17, 19)
        val row = d.line(card, d.box(true))
        d.add(row, symbol, 38, 38).background = d.rounded(d.tint, 19)
        symbol.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        d.gap(row, 10)
        val labels = d.add(row, d.box(false), 0, AUTO, 1f)
        d.line(labels, messageView)
        messageView.id = android.R.id.message
        messageView.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        d.gap(labels, 4)
        val channel = if (includeBeta) "Бета-канал" else "Стабильный канал"
        d.line(labels, d.label("Castflow $version · $channel", 15, d.muted))
        d.gap(card, 12)
        d.line(card, actions)
        negative.setTextColor(d.accent)
        d.tap(negative, Color.TRANSPARENT, 17, null, dialog::dismiss)
        for (action in listOf(negative, button)) {
            action.textSize = 14f
            action.minHeight = d.dp(48)
            action.minWidth = d.dp(48)
            action.background = InsetDrawable(action.background, 0, d.dp(5), 0, d.dp(5))
            d.pad(action, 16, 8)
        }
        d.add(actions, negative, AUTO, AUTO).id = android.R.id.button2
        d.add(actions, button, AUTO, AUTO).id = android.R.id.button1
        dialog.setContentView(ScrollView(activity).apply { addView(card) })
        dialog.window?.apply {
            setBackgroundDrawableResource(android.R.color.transparent)
            setGravity(Gravity.CENTER)
        }
        dialog.setCanceledOnTouchOutside(true)
        dialog.setOnDismissListener {
            cancel()
            closed(this)
        }
    }

    fun show() {
        dialog.show()
        dialog.window?.setLayout(d.dp(width), AUTO)
        startCheck()
    }

    fun onStop() {
        if (external == 0) close()
    }

    private fun cancel() {
        generation++
        ready = null
        job?.cancel(true)
        job = null
    }

    fun close() {
        cancel()
        dialog.dismiss()
    }

    private fun status(message: String, label: String? = null, action: () -> Unit = {}) {
        messageView.text = message
        button.visibility = if (label == null) View.GONE else View.VISIBLE
        button.isEnabled = label != null
        button.text = label
        actions.gravity = if (label == null) Gravity.CENTER else Gravity.END or Gravity.CENTER_VERTICAL
        if (label != null) {
            // Measure the actual labels at the user's font scale before choosing a row or column.
            val unconstrained = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            negative.measure(unconstrained, unconstrained)
            button.measure(unconstrained, unconstrained)
            val gap = d.dp(12)
            val stack = negative.measuredWidth + button.measuredWidth + gap > d.dp(width) - 2 * d.dp(17)
            actions.orientation = if (stack) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            button.layoutParams = LinearLayout.LayoutParams(AUTO, AUTO).apply {
                if (stack) topMargin = gap else marginStart = gap
            }
        }
        button.setOnClickListener { if (active() && job == null && external == 0) action() }
    }

    private fun current(ticket: Int) = generation == ticket && active()

    private fun active() = dialog.isShowing &&
        !activity.isFinishing && !activity.isDestroyed && preferences.includeBeta == includeBeta

    private fun <T> runTask(work: () -> T, failed: (Exception) -> Unit, success: (T) -> Unit) {
        val ticket = ++generation
        try {
            job = executor.submit {
                try {
                    val result = work()
                    activity.runOnUiThread {
                        if (current(ticket)) {
                            job = null
                            success(result)
                        }
                    }
                } catch (e: Exception) {
                    activity.runOnUiThread {
                        if (current(ticket)) {
                            job = null
                            failed(e)
                        }
                    }
                }
            }
        } catch (e: RejectedExecutionException) { failed(e) }
    }

    private fun startCheck() {
        status("Проверяю обновления…")
        runTask({ check(version) }, { retry("Не удалось проверить обновления.") }) { result ->
            when (result) {
                is UpdateCheck.Result.Available -> {
                    val apk = result.apk
                    if (!UpdateCheck.isUpgrade(version, result.version, includeBeta) ||
                        (apk != null && apk.version != result.version)) retry("Предложение обновления устарело.")
                    else if (apk == null) retry("Доступно обновление ${result.version}, но нет проверяемого APK.")
                    else status("Доступно обновление ${result.version}. Размер ${(apk.size + 1023) / 1024} КБ.",
                        "Скачать APK") { startDownload(apk) }
                }
                is UpdateCheck.Result.Current -> if (result.installedAhead) {
                    status("Установленная версия новее опубликованной (${result.published}).")
                } else {
                    symbol.set("downloaded", "Версия актуальна")
                    status("Установлена последняя версия")
                }
                UpdateCheck.Result.NoRelease -> status("Для этого канала пока нет опубликованных версий.")
                is UpdateCheck.Result.Error -> retry(when (result.reason) {
                    UpdateCheck.Reason.NETWORK -> "Нет связи с GitHub. Проверьте интернет."
                    UpdateCheck.Reason.TIMEOUT -> "GitHub не ответил вовремя."
                    UpdateCheck.Reason.RATE_LIMIT -> "GitHub ограничил число запросов. Попробуйте позже."
                    UpdateCheck.Reason.HTTP -> "Сейчас не удалось получить список релизов GitHub."
                    UpdateCheck.Reason.RESPONSE -> "Не удалось прочитать полный список релизов GitHub."
                    UpdateCheck.Reason.UNSUPPORTED_VERSION -> "Не удалось распознать установленную версию."
                })
            }
        }
    }

    private fun retry(message: String) = status(message, "Повторить") { startCheck() }

    private fun startDownload(apk: UpdateCheck.Apk) {
        negative.text = "Отмена"
        status("Загрузка ${apk.version} · 0%")
        val ticket = generation + 1
        runTask({
            download(apk) { percent ->
                activity.runOnUiThread {
                    if (current(ticket) && job != null) status(if (percent == 100) "Проверяю APK…"
                        else "Загрузка ${apk.version} · $percent%")
                }
            }
        }, { error ->
            negative.text = "Закрыть"
            if (error is IllegalArgumentException) retry("APK не прошёл проверку. Установка заблокирована.")
            else status("Не удалось скачать APK. Проверьте сеть и свободное место.", "Повторить") { startDownload(apk) }
        }) { file ->
            negative.text = "Закрыть"
            ready = apk to file
            prompt()
        }
    }

    private fun prompt(note: String = "") {
        val (apk, file) = ready ?: return
        val message = note + "Версия ${apk.version} проверена."
        if (!ApkUpdate.allowed(activity)) {
            status("$message Разрешите установку из Castflow в настройках Android.", "Настройки") {
                launch(ApkUpdate.permission(activity), ApkUpdate.SETTINGS)
            }
        } else status("$message Подтвердите установку в Android.", "Установить") {
            status("Проверяю APK перед установкой…")
            runTask({ ApkUpdate.installer(activity, file, apk) },
                { retry("Не удалось проверить APK или открыть установщик Android.") }) {
                launch(it, ApkUpdate.INSTALL)
            }
        }
    }

    private fun launch(intent: android.content.Intent, code: Int) {
        external = code
        try {
            activity.startActivityForResult(intent, code)
        } catch (_: RuntimeException) {
            external = 0
            retry("Android не смог открыть системное окно.")
        }
    }

    fun returned(code: Int, result: Int) {
        if (code != external || external == 0 || !active()) return
        external = 0
        if (code == ApkUpdate.INSTALL && result == Activity.RESULT_OK) close()
        else prompt(when {
            code == ApkUpdate.INSTALL -> "Установка отменена или не завершена. "
            !ApkUpdate.allowed(activity) -> "Разрешение не выдано. "
            else -> ""
        })
    }
}
