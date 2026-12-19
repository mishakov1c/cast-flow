// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import java.util.concurrent.Executor

internal class OpmlUi(
    private val activity: Activity,
    private val library: Library,
    private val executor: Executor,
    private val onChanged: (Library.State) -> Unit
) {
    private var busy = false
    private val alive get() = !activity.isDestroyed && !activity.isFinishing

    fun show() {
        if (busy || !alive) return
        AlertDialog.Builder(activity).setTitle("Подписки OPML")
            .setItems(arrayOf("Импортировать", "Экспортировать")) { _, index ->
                if (index == 0) launch(Intent(Intent.ACTION_OPEN_DOCUMENT)
                    .addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), IMPORT)
                else AlertDialog.Builder(activity).setTitle("Экспортировать подписки?")
                    .setMessage("Файл содержит только подписки. В адресах лент могут быть приватные ключи. Не отправляйте файл незнакомым.")
                    .setNegativeButton("Отмена", null).setPositiveButton("Выбрать файл") { _, _ ->
                        launch(Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                            .setType("text/x-opml").putExtra(Intent.EXTRA_TITLE, "Castflow.opml"), EXPORT)
                    }.show()
            }.setNegativeButton("Закрыть", null).show()
    }

    fun importDocument() {
        if (!busy && alive) launch(Intent(Intent.ACTION_OPEN_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), IMPORT)
    }

    fun exportDocument() {
        if (busy || !alive) return
        AlertDialog.Builder(activity).setTitle("Экспортировать подписки?")
            .setMessage("Файл содержит только подписки. В адресах лент могут быть приватные ключи. Не отправляйте файл незнакомым.")
            .setNegativeButton("Отмена", null).setPositiveButton("Выбрать файл") { _, _ ->
                launch(Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                    .setType("text/x-opml").putExtra(Intent.EXTRA_TITLE, "Castflow.opml"), EXPORT)
            }.show()
    }

    private fun launch(intent: Intent, code: Int) {
        try { activity.startActivityForResult(intent, code) }
        catch (_: ActivityNotFoundException) { message("Системный выбор файлов недоступен.") }
        catch (_: SecurityException) { message("Системный выбор файлов недоступен.") }
    }

    fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?): Boolean {
        if (requestCode != IMPORT && requestCode != EXPORT) return false
        if (resultCode != Activity.RESULT_OK || busy || !alive) return true
        val uri = data?.data
        if (uri?.scheme != "content") { message("Выберите файл в системном окне."); return true }
        if (requestCode == IMPORT) importPreview(uri)
        else work("Не удалось записать OPML. Проверьте выбранное место.") {
            val bytes = Opml.export(library.opmlSubscriptions())
            requireNotNull(activity.contentResolver.openOutputStream(uri, "wt")).use { it.write(bytes) }
            val done: () -> Unit = { message("Подписки экспортированы.") }
            done
        }
        return true
    }

    private fun importPreview(uri: Uri) {
        work("Не удалось прочитать OPML. Проверьте, что это файл подписок до 1 МБ.") {
            val parsed = requireNotNull(activity.contentResolver.openInputStream(uri)).use(Opml::parse)
            val preview = Opml.preview(parsed, library.opmlSubscriptions().map { it.url })
            val done: () -> Unit = { previewDialog(preview) }
            done
        }
    }

    private fun previewDialog(preview: Opml.Preview) {
        val summary = buildString {
            append("Новых: ").append(preview.additions.size)
            append("\nУже есть: ").append(preview.existing)
            append("\nПовторов в файле: ").append(preview.duplicates)
            append("\nПропущено: ").append(preview.skipped)
            if (preview.additions.isEmpty()) append("\n\nНет новых HTTPS-подписок.")
            else {
                append("\n\nВыпуски не загружаются автоматически.\n")
                preview.additions.take(50).forEach {
                    val display = Opml.safeTitleForPreview(it)
                    append("\n").append(display).append("  ·  ").append(Opml.safeLocation(it.url))
                }
                if (preview.additions.size > 50) append("\n\nИ ещё: ").append(preview.additions.size - 50)
            }
        }
        val dialog = AlertDialog.Builder(activity).setTitle("Предпросмотр OPML").setMessage(summary)
            .setNegativeButton("Закрыть", null)
        if (preview.additions.isNotEmpty()) dialog.setPositiveButton("Добавить") { _, _ ->
            work("Не удалось сохранить подписки. Изменения отменены.") {
                val added = library.addOpmlSubscriptions(preview.additions)
                val updated = runCatching { library.load() }.getOrNull()
                val done: () -> Unit = {
                    if (updated != null) onChanged(updated)
                    message("Добавлено подписок: " + added +
                        (if (updated == null) "\nОткройте библиотеку заново, чтобы обновить список." else ""))
                }
                done
            }
        }
        dialog.show()
    }

    private fun work(error: String, block: () -> (() -> Unit)) {
        if (busy || !alive) return
        busy = true
        try {
            executor.execute {
                val complete = try { block() } catch (_: Exception) { { message(error) } }
                activity.runOnUiThread {
                    busy = false
                    if (alive) complete()
                }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            busy = false
            message(error)
        }
    }

    private fun message(text: String) {
        if (alive) AlertDialog.Builder(activity).setTitle("Подписки OPML").setMessage(text)
            .setPositiveButton("ОК", null).show()
    }

    private companion object { const val IMPORT = 6103; const val EXPORT = 6104 }
}
