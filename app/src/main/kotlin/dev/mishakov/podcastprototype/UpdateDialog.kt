// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.view.View
import android.widget.TextView
import android.widget.Toast
import java.util.concurrent.ExecutorService
import java.util.concurrent.Future
import java.util.concurrent.RejectedExecutionException

/** The About dialog is the only caller. It owns and cancels a single explicit check. */
internal class UpdateDialog(
    private val activity: Activity,
    private val version: String,
    private val executor: ExecutorService,
    private val check: (String) -> UpdateCheck.Result,
    licenses: () -> Unit,
    closed: (UpdateDialog) -> Unit,
) {
    private var job: Future<*>? = null
    private val installed = activity.getString(R.string.app_name) + " " + version
    private val dialog = AlertDialog.Builder(activity)
        .setTitle("О приложении")
        .setMessage("$installed\n\nПроверка обращается только к публичным релизам Castflow на GitHub.")
        .setPositiveButton("Проверить обновления", null)
        .setNegativeButton("Закрыть", null)
        .setNeutralButton("Лицензии") { _, _ -> licenses() }
        .create()

    init {
        dialog.setOnDismissListener {
            job?.cancel(true)
            job = null
            closed(this)
        }
    }

    fun show() {
        dialog.show()
        dialog.findViewById<TextView>(android.R.id.message)?.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { startCheck() }
    }

    fun close() {
        job?.cancel(true)
        job = null
        dialog.dismiss()
    }

    private fun startCheck() {
        if (!dialog.isShowing || job != null || activity.isFinishing || activity.isDestroyed) return
        val button = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        button.isEnabled = false
        dialog.setMessage("$installed\n\nПроверяю обновления…")
        try {
            job = executor.submit {
                val outcome = check(version)
                activity.runOnUiThread {
                    if (dialog.isShowing && !activity.isFinishing && !activity.isDestroyed) {
                        job = null
                        render(outcome)
                    }
                }
            }
        } catch (_: RejectedExecutionException) {
            render(UpdateCheck.Result.Error(UpdateCheck.Reason.NETWORK))
        }
    }

    private fun render(result: UpdateCheck.Result) {
        val message = when (result) {
            is UpdateCheck.Result.Available -> if (result.apkUrl != null)
                "Доступно обновление ${result.version}. APK откроется в браузере. Установку запускаете вы."
            else "Доступно обновление ${result.version}, но у релиза пока нет установочного APK."
            is UpdateCheck.Result.Current -> if (result.installedAhead)
                "Установленная версия новее опубликованной (${result.published})."
            else "Установлена последняя версия для этого канала."
            UpdateCheck.Result.NoRelease -> "В GitHub пока нет опубликованных версий для этого канала."
            is UpdateCheck.Result.Error -> when (result.reason) {
                UpdateCheck.Reason.NETWORK -> "Нет связи с GitHub. Проверьте интернет и попробуйте снова."
                UpdateCheck.Reason.TIMEOUT -> "GitHub не ответил вовремя. Попробуйте снова."
                UpdateCheck.Reason.RATE_LIMIT -> "GitHub ограничил число запросов. Попробуйте позже."
                UpdateCheck.Reason.HTTP -> "Сейчас не удалось получить список релизов GitHub."
                UpdateCheck.Reason.RESPONSE -> "Не удалось прочитать полный список релизов GitHub."
                UpdateCheck.Reason.UNSUPPORTED_VERSION -> "Не удалось распознать установленную версию."
            }
        }
        dialog.setMessage("$installed\n\n$message")
        val button = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        button.isEnabled = true
        when (result) {
            is UpdateCheck.Result.Available -> {
                button.text = if (result.apkUrl != null) "Скачать APK" else "Открыть релиз"
                button.setOnClickListener { open(result.apkUrl ?: result.releaseUrl) }
            }
            else -> {
                if (result is UpdateCheck.Result.Error && result.reason == UpdateCheck.Reason.UNSUPPORTED_VERSION) {
                    button.text = "Открыть релизы"
                    button.setOnClickListener { open(UpdateCheck.RELEASES) }
                } else {
                    button.text = if (result is UpdateCheck.Result.Error) "Повторить" else "Проверить снова"
                    button.setOnClickListener { startCheck() }
                }
            }
        }
    }

    private fun open(url: String) {
        try {
            activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE))
            close()
        } catch (_: RuntimeException) {
            Toast.makeText(activity, "Не удалось открыть GitHub в браузере.", Toast.LENGTH_SHORT).show()
        }
    }
}
