// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CopyOnWriteArraySet

internal enum class TransferMode { NONE, QUEUED, DOWNLOADING, READY, FAILED }
internal data class TransferView(
    val mode: TransferMode, val bytes: Long = 0L, val total: Long = -1L,
    val reason: String? = null
)

internal const val EPISODE_CAP = 512L * 1024 * 1024
private const val TOTAL_CAP = 2L * 1024 * 1024 * 1024
internal const val MIN_FREE_SPACE = 48L * 1024 * 1024
internal const val DOWNLOAD_SPACE = "Недостаточно места для выпуска. Освободите место и повторите."
internal const val DOWNLOAD_SIZE = "Выпуск больше 512 МБ и не помещается в загрузку."
internal const val DOWNLOAD_LIMIT = "Загрузки достигли 2 ГБ. Удалите ненужные файлы."
internal const val DOWNLOAD_STOPPED = "Загрузка прервана. Можно повторить."
internal const val DOWNLOAD_MISSING = "Файл не удалось открыть. Скачайте выпуск ещё раз."

internal fun episodeKey(source: String, audio: String): String {
    val hash = MessageDigest.getInstance("SHA-256")
    hash.update(source.encodeToByteArray())
    hash.update(0.toByte())
    return hash.digest(audio.encodeToByteArray()).joinToString("") {
        (it.toInt() and 255).toString(16).padStart(2, '0')
    }
}
internal fun episodeKey(episode: Podcast.Episode) = episodeKey(episode.source, episode.storageAudio)
internal fun episodeKeys(episode: Podcast.Episode) = episode.anchors().map { episodeKey(episode.source, it) }

/** Only completed files become visible; a durable intent marks interrupted work after process death. */
internal class DownloadFiles(private val root: File, private val free: () -> Long = { root.usableSpace }) {
    private companion object {
        val key = Regex("[a-f0-9]{64}")
        val owned = Regex("[a-f0-9]{64}(?:\\.audio|\\.pending|\\.bad|\\.[a-f0-9-]{36}\\.part)")
    }

    private fun file(id: String, suffix: String): File {
        require(key.matches(id))
        return File(root, "$id.$suffix")
    }
    private fun ensureDirectory() {
        if (!root.isDirectory && !root.mkdirs()) throw Problem(DOWNLOAD_SPACE)
    }
    private fun mark(id: String, suffix: String) {
        val f = file(id, suffix)
        if (!f.exists() && !f.createNewFile() && !f.isFile) throw IOException()
    }

    fun prepare(id: String) {
        ensureDirectory()
        checkSpace(id, 0L, -1L)
        mark(id, "pending")
    }

    fun snapshot(id: String): TransferView {
        val audio = file(id, "audio")
        if (file(id, "bad").exists()) return TransferView(TransferMode.FAILED, reason = DOWNLOAD_MISSING)
        if (audio.isFile && audio.length() in 1L..EPISODE_CAP) {
            val bytes = audio.length()
            return TransferView(TransferMode.READY, bytes, bytes)
        }
        return if (file(id, "pending").exists()) TransferView(TransferMode.FAILED, reason = DOWNLOAD_STOPPED)
        else TransferView(TransferMode.NONE)
    }

    fun audio(id: String): File? =
        file(id, "audio").takeIf { it.isFile && it.length() in 1L..EPISODE_CAP && !file(id, "bad").exists() }

    fun checkSpace(id: String, copied: Long, total: Long) {
        if (total > EPISODE_CAP || copied > EPISODE_CAP) throw Problem(DOWNLOAD_SIZE)
        val size = maxOf(copied, total, 0L)
        if (free() < MIN_FREE_SPACE + maxOf(0L, total - copied)) throw Problem(DOWNLOAD_SPACE)
        val other = root.listFiles()?.filter { it.name.endsWith(".audio") && it.name != "$id.audio" }
            ?.sumOf { it.length().coerceIn(0L, TOTAL_CAP) } ?: 0
        if (other + size > TOTAL_CAP) throw Problem(DOWNLOAD_LIMIT)
    }

    fun part(id: String, token: UUID) = file(id, "$token.part")

    fun commit(id: String, partial: File) {
        val size = partial.length()
        if (size !in 1L..EPISODE_CAP) throw IOException()
        // After the move the cache either contains the older validated file or the new complete file.
        Files.move(partial.toPath(), file(id, "audio").toPath(),
            StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        file(id, "bad").delete()
        file(id, "pending").delete()
    }

    fun reject(id: String) {
        if (file(id, "audio").isFile) mark(id, "bad")
    }

    fun cancel(id: String) { file(id, "pending").delete() }

    fun delete(id: String) {
        val existing = file(id, "audio")
        if (existing.exists() && !existing.delete()) throw Problem("Не удалось удалить скачанный файл.")
        file(id, "bad").delete()
        cancel(id)
    }

    fun cleanupInterruptedParts() {
        root.listFiles()?.filter { it.name.endsWith(".part") && owned.matches(it.name) }
            ?.forEach { it.delete() }
    }

    fun pruneUnreferenced(known: Set<String>) {
        root.listFiles()?.filter { owned.matches(it.name) && it.name.substringBefore('.') !in known }
            ?.forEach { it.delete() }
    }
}

/** Process-local ownership plus the private on-disk journal; no implicit retry or boot restart. */
internal class EpisodeDownloads private constructor(context: Context) {
    companion object {
        const val MAX_QUEUE = 8
        @Volatile private var instance: EpisodeDownloads? = null
        fun get(context: Context): EpisodeDownloads = instance ?: synchronized(this) {
            instance ?: EpisodeDownloads(context.applicationContext).also { instance = it }
        }
    }
    internal class Task(val key: String, val episode: Podcast.Episode, val transport: Transport) {
        val token = UUID.randomUUID()
        @Volatile var canceled = false
        var view = TransferView(TransferMode.QUEUED)
        var changedAt = 0L
    }

    private val files = DownloadFiles(File(context.noBackupFilesDir, "episode-downloads-v1")).apply {
        cleanupInterruptedParts()
    }
    private val tasks = linkedMapOf<String, Task>()
    private val failures = mutableMapOf<String, TransferView>()
    private val listeners = CopyOnWriteArraySet<(String, Boolean) -> Unit>()
    private val main = Handler(Looper.getMainLooper())

    fun addListener(listener: (String, Boolean) -> Unit) { listeners.add(listener) }
    fun removeListener(listener: (String, Boolean) -> Unit) { listeners.remove(listener) }

    private fun inform(id: String, structural: Boolean) {
        if (listeners.isNotEmpty()) main.post { listeners.forEach { it(id, structural) } }
    }

    @Synchronized fun view(episode: Podcast.Episode): TransferView {
        val ids = episodeKeys(episode)
        val views = ids.map(::viewKey)
        // A complete alias is playable even while an older duplicate task finishes.
        return views.firstOrNull { it.mode == TransferMode.READY }
            ?: views.firstOrNull { it.mode == TransferMode.DOWNLOADING }
            ?: views.firstOrNull { it.mode == TransferMode.QUEUED }
            ?: views.firstOrNull { it.mode == TransferMode.FAILED }
            ?: TransferView(TransferMode.NONE)
    }
    @Synchronized fun viewKey(id: String): TransferView = tasks[id]?.view ?: failures[id] ?: files.snapshot(id)
    @Synchronized fun offline(episode: Podcast.Episode): File? =
        episodeKeys(episode).firstNotNullOfOrNull(files::audio)
    @Synchronized fun retain(episode: Podcast.Episode): Boolean =
        episodeKeys(episode).any { id -> id in tasks || files.audio(id) != null ||
            files.snapshot(id).mode == TransferMode.FAILED }


    @Synchronized fun enqueue(episode: Podcast.Episode, transport: Transport): Boolean {
        val id = episodeKey(episode)
        if (episodeKeys(episode).any { it in tasks || files.audio(it) != null }) return false
        if (tasks.size >= MAX_QUEUE) throw Problem("В очереди уже 8 выпусков. Дождитесь загрузки или отмените одну.")
        files.prepare(id)
        failures.remove(id)
        tasks[id] = Task(id, episode, transport)
        inform(id, true)
        return true
    }

    @Synchronized fun startFailed(episode: Podcast.Episode) {
        val id = episodeKey(episode)
        val task = tasks[id] ?: return
        if (task.view.mode != TransferMode.QUEUED) return
        failed(task, "Android не запустил загрузку. Откройте приложение и повторите.")
    }

    @Synchronized fun pending() = tasks.size
    @Synchronized fun notificationView(): TransferView? =
        tasks.values.firstOrNull { it.view.mode == TransferMode.DOWNLOADING }?.view

    @Synchronized fun next(): Task? = tasks.values.firstOrNull { it.view.mode == TransferMode.QUEUED }?.also {
        it.view = TransferView(TransferMode.DOWNLOADING)
        inform(it.key, true)
    }

    fun run(task: Task, progress: () -> Unit) {
        val partial = files.part(task.key, task.token)
        try {
            if (task.canceled) throw InterruptedIOException()
            FileOutputStream(partial).use { out ->
                task.transport.copyEpisode(task.episode.audio, out, { task.canceled }) { bytes, total ->
                    synchronized(this) {
                        if (task.canceled || tasks[task.key] !== task) throw InterruptedIOException()
                        val old = task.view
                        if (bytes == 0L || bytes / (4L * 1024 * 1024) != old.bytes / (4L * 1024 * 1024)) {
                            files.checkSpace(task.key, bytes, total)
                        }
                        task.view = TransferView(TransferMode.DOWNLOADING, bytes, total)
                        val now = SystemClock.elapsedRealtime()
                        if (bytes == 0L || now - task.changedAt >= 500L) {
                            task.changedAt = now
                            inform(task.key, false)
                            progress()
                        }
                    }
                }
                out.fd.sync()
            }
            synchronized(this) {
                if (task.canceled || tasks[task.key] !== task) throw InterruptedIOException()
                files.commit(task.key, partial)
                tasks.remove(task.key)
                inform(task.key, true)
            }
        } catch (failure: Exception) {
            synchronized(this) {
                if (tasks[task.key] === task && !task.canceled) {
                    val explanation = if (files.snapshot(task.key).mode != TransferMode.READY)
                        Problem.message(failure, "Не удалось скачать выпуск. Проверьте сеть и свободное место.")
                    else DOWNLOAD_STOPPED
                    failed(task, explanation)
                }
            }
        } finally {
            partial.delete()
        }
    }

    private fun failed(task: Task, reason: String) {
        tasks.remove(task.key)
        failures[task.key] = TransferView(TransferMode.FAILED, reason = reason)
        inform(task.key, true)
    }

    private fun removeTask(task: Task, interrupted: Boolean) {
        task.canceled = true
        if (interrupted) failed(task, DOWNLOAD_STOPPED)
        else {
            tasks.remove(task.key)
            failures.remove(task.key)
            files.cancel(task.key)
            inform(task.key, true)
        }
    }

    @Synchronized fun cancel(episode: Podcast.Episode) {
        episodeKeys(episode).mapNotNull(tasks::get).forEach { removeTask(it, interrupted = false) }
    }

    @Synchronized fun cancelAll(interrupted: Boolean) {
        tasks.values.toList().forEach { removeTask(it, interrupted) }
    }

    @Synchronized fun delete(episode: Podcast.Episode) {
        for (id in episodeKeys(episode)) {
            tasks[id]?.let { removeTask(it, interrupted = false) }
            files.delete(id)
            failures.remove(id)
            inform(id, true)
        }
    }

    @Synchronized fun unusable(episode: Podcast.Episode, actualCopy: File? = offline(episode)) {
        val id = actualCopy?.name?.substringBefore('.') ?: return
        if (id !in episodeKeys(episode)) return
        runCatching { files.reject(id) }
        inform(id, true)
    }

    @Synchronized fun prune(episodes: List<Podcast.Episode>) {
        if (tasks.isEmpty()) {
            val known = episodes.flatMapTo(hashSetOf(), ::episodeKeys)
            files.pruneUnreferenced(known)
            failures.keys.retainAll(known)
        }
    }
}
