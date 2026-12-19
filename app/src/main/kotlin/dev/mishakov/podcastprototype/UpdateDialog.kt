// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype

import android.app.Activity
import android.app.AlertDialog
import android.view.View
import android.widget.TextView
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
    private var job: Future<*>? = null
    private var generation = 0
    private var external = 0
    private var ready: Pair<UpdateCheck.Apk, File>? = null
    private val heading = "Castflow $version"
    private val dialog = AlertDialog.Builder(activity)
        .setTitle("Обновление Castflow")
        .setMessage(heading)
        .setPositiveButton("Повторить", null)
        .setNegativeButton("Закрыть", null)
        .create()
    private val button get() = dialog.getButton(AlertDialog.BUTTON_POSITIVE)

    init {
        dialog.setOnDismissListener {
            cancel()
            closed(this)
        }
    }

    fun show() {
        dialog.show()
        dialog.findViewById<TextView>(android.R.id.message)?.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        startCheck()
    }

    fun onStop() {
        if (external == 0) close()
    }

    private fun cancel() {
        generation++
        job?.cancel(true)
        job = null
    }

    fun close() {
        cancel()
        dialog.dismiss()
    }

    private fun status(message: String, label: String? = null, action: () -> Unit = {}) {
        dialog.setMessage("$heading\n\n$message")
        button.visibility = if (label == null) View.GONE else View.VISIBLE
        button.isEnabled = label != null
        button.text = label
        button.setOnClickListener { if (job == null && external == 0) action() }
    }

    private fun current(ticket: Int) = generation == ticket && dialog.isShowing &&
        !activity.isFinishing && !activity.isDestroyed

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
                    if (apk == null) retry("Доступно обновление ${result.version}, но нет проверяемого APK.")
                    else status("Доступно обновление ${result.version}. Размер ${(apk.size + 1023) / 1024} КБ.",
                        "Скачать APK") { startDownload(apk) }
                }
                is UpdateCheck.Result.Current -> status(if (result.installedAhead)
                    "Установленная версия новее опубликованной (${result.published})."
                    else "Установлена последняя версия для этого канала.")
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
        val negative = dialog.getButton(AlertDialog.BUTTON_NEGATIVE)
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
        if (code != external || external == 0) return
        external = 0
        if (code == ApkUpdate.INSTALL && result == Activity.RESULT_OK) close()
        else prompt(when {
            code == ApkUpdate.INSTALL -> "Установка отменена или не завершена. "
            !ApkUpdate.allowed(activity) -> "Разрешение не выдано. "
            else -> ""
        })
    }
}
