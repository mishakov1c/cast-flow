// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.AtomicFile
import android.util.LruCache
import java.io.File
import java.io.IOException
import java.lang.ref.WeakReference
import java.security.MessageDigest
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

internal const val MAX_ARTWORK_BYTES = 4 * 1024 * 1024

/** Visibility token only; workers never touch View geometry or keep a row alive. */
internal class ArtworkPermit {
    @Volatile var visible = false
}

/** Bounded, install-local thumbnails. The activity opts in only for artwork it displays. */
internal class ArtworkLoader(context: Context, private val transport: Transport) {
    private data class Request(val sources: List<String>, val download: Boolean, val media: Boolean = false)

    private interface Target {
        fun active(): Boolean
        fun same(other: Target): Boolean
        fun display(bitmap: Bitmap)
    }

    private class ViewTarget(view: Design.Artwork, val permit: ArtworkPermit?) : Target {
        val view = WeakReference(view)
        override fun active() = view.get() != null && permit?.visible != false
        override fun same(other: Target) = other is ViewTarget && view.get() === other.view.get()
        override fun display(bitmap: Bitmap) { view.get()?.display(bitmap) }
    }

    private class MediaTarget(private val permit: ArtworkPermit, private val receive: (Bitmap) -> Unit) : Target {
        override fun active() = permit.visible
        override fun same(other: Target) = other is MediaTarget && permit === other.permit
        override fun display(bitmap: Bitmap) { if (active()) receive(bitmap) }
    }

    private class Pending {
        private val targets = mutableListOf<Target>()
        private var finished = false

        /** null means the worker is already closing; a new one may replace it. */
        @Synchronized fun add(target: Target): Boolean? {
            if (finished) return null
            targets.removeAll { !it.active() || it.same(target) }
            if (targets.size >= 16) return false
            targets.add(target)
            return true
        }

        @Synchronized fun active(): Boolean {
            if (finished || !targets.any(Target::active)) {
                finished = true
                return false
            }
            return true
        }

        @Synchronized fun finish() { finished = true }
        @Synchronized fun activeTargets() = targets.filter(Target::active)
    }

    private val folder = File(context.cacheDir, "podcast-art-v1")
    private val main = Handler(Looper.getMainLooper())
    private val work = ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, ArrayBlockingQueue(5))
    private val reading = mutableMapOf<Request, Pending>()
    private val failed = LruCache<String, Long>(80)
    private val memory = object : LruCache<String, Bitmap>(8 * 1024 * 1024) {
        override fun sizeOf(key: String, bitmap: Bitmap) = bitmap.allocationByteCount
    }
    @Volatile var visible = false
    @Volatile private var closed = false

    // Main thread only. False means the bounded queue is full; a visible row
    // can retry, while its permit stops obsolete queued work during a scroll.
    fun bind(view: Design.Artwork, episode: String, show: String, download: Boolean,
             permit: ArtworkPermit? = null): Boolean {
        if (closed) return true
        val sources = listOf(episode, show).map(Link::artworkOrEmpty).filter(String::isNotEmpty).distinct()
        if (sources.isEmpty()) return true
        memory.get(sources[0])?.let {
            view.display(it)
            return true
        }
        if (sources.size > 1) memory.get(sources[1])?.let(view::display)
        return enqueue(Request(sources, download && visible), ViewTarget(view, permit))
    }

    /** Same bounded cache and asynchronous fallback policy as UI thumbnails.
     * The callback receives a small binder-safe bitmap on the main thread. */
    fun loadForMedia(episode: String, show: String, download: Boolean,
                     permit: ArtworkPermit, receive: (Bitmap) -> Unit): Boolean {
        if (closed || !permit.visible) return true
        val sources = listOf(episode, show).map(Link::artworkOrEmpty).filter(String::isNotEmpty).distinct()
        if (sources.isEmpty()) return true
        // Even an in-memory image is scaled on the worker, never on the player thread.
        return enqueue(Request(sources, download && visible, media = true), MediaTarget(permit, receive))
    }

    private fun enqueue(request: Request, target: Target): Boolean {
        val sources = request.sources
        reading[request]?.add(target)?.let { return it }
        val pending = Pending()
        pending.add(target)
        reading[request] = pending
        try {
            work.execute {
                try {
                    if (closed || !pending.active()) return@execute
                    var known: Bitmap? = null
                    val stored = sources.indexOfFirst {
                        known = memory.get(it) ?: cached(it)
                        known != null
                    }
                    // A cached show cover is useful immediately while attempting
                    // the preferred episode cover. A miss never hides the placeholder.
                    known?.let { dispatch(pending, it, request.media) }
                    if (request.download && visible && !closed && pending.active()) {
                        val count = if (stored >= 0) stored else sources.size
                        sources.take(count).firstNotNullOfOrNull {
                            if (pending.active()) fetch(it, pending::active) else null
                        }?.let { dispatch(pending, it, request.media) }
                    }
                } finally {
                    pending.finish()
                    main.post { if (reading[request] === pending) reading.remove(request) }
                }
            }
            return true
        } catch (_: RejectedExecutionException) {
            reading.remove(request)
            return false
        }
    }

    fun close() {
        visible = false
        closed = true
        reading.clear()
        work.shutdownNow()
    }

    private fun dispatch(pending: Pending, bitmap: Bitmap, media: Boolean) {
        val result = if (media) mediaBitmap(bitmap) ?: return else bitmap
        main.post {
            if (!closed) pending.activeTargets().forEach { it.display(result) }
        }
    }

    private fun cached(source: String): Bitmap? = synchronized(diskLock) {
        try {
            val file = fileFor(source)
            if (file.length() !in 1..MAX_CACHE_FILE.toLong()) return@synchronized null
            val result = decode(file.readBytes())
            if (result == null) file.delete()
            else {
                file.setLastModified(System.currentTimeMillis())
                memory.put(source, result)
            }
            result
        } catch (_: IOException) {
            null
        } catch (_: RuntimeException) {
            null
        }
    }

    private fun fetch(source: String, active: () -> Boolean): Bitmap? {
        if (closed || !visible || Thread.currentThread().isInterrupted || !active()) return null
        memory.get(source)?.let { return it }
        val key = folder.absolutePath + "|" + source
        val gate = synchronized(fetchGates) {
            fetchGates.getOrPut(key) { FetchGate() }.also { it.users++ }
        }
        try {
            // Only artwork workers for the same cache entry wait here. Never hold
            // a global/disk lock over HTTP, or perform any of this on the player thread.
            return synchronized(gate) {
                if (closed || !visible || Thread.currentThread().isInterrupted || !active()) return@synchronized null
                memory.get(source)?.let { return@synchronized it }
                gate.image?.let { memory.put(source, it); return@synchronized it }
                cached(source)?.let { return@synchronized it }
                val now = SystemClock.elapsedRealtime()
                if (gate.failed || (failed.get(source) ?: 0L) > now) return@synchronized null
                val image = try {
                    decode(transport.artwork(source))
                } catch (_: IOException) {
                    null
                } catch (_: RuntimeException) {
                    null
                }
                if (image == null) {
                    // A canceled or closed worker cannot poison another current request.
                    if (!closed && !Thread.currentThread().isInterrupted && active()) {
                        gate.failed = true
                        failed.put(source, now + TimeUnit.MINUTES.toMillis(5))
                    }
                    return@synchronized null
                }
                gate.image = image
                if (!closed && !Thread.currentThread().isInterrupted) {
                    memory.put(source, image)
                    write(source, image)
                }
                image
            }
        } finally {
            synchronized(fetchGates) {
                if (--gate.users == 0) fetchGates.remove(key)
            }
        }
    }

    private fun fileFor(source: String): File {
        val digest = MessageDigest.getInstance("SHA-256").digest(source.toByteArray(Charsets.UTF_8))
        val name = buildString {
            for (byte in digest) {
                val n = byte.toInt() and 255
                append("0123456789abcdef"[n ushr 4]).append("0123456789abcdef"[n and 15])
            }
        }
        return File(folder, "$name.png")
    }

    private fun write(source: String, image: Bitmap) = synchronized(diskLock) {
        try {
            if (!folder.isDirectory && !folder.mkdirs()) return@synchronized
            val file = AtomicFile(fileFor(source))
            val out = file.startWrite()
            try {
                if (!image.compress(Bitmap.CompressFormat.PNG, 100, out) || out.channel.size() > MAX_CACHE_FILE)
                    throw IOException()
                file.finishWrite(out)
            } catch (_: IOException) {
                file.failWrite(out)
            } catch (_: RuntimeException) {
                file.failWrite(out)
            }
            val files = folder.listFiles { entry -> cachedFile.matches(entry.name) }.orEmpty()
                .sortedByDescending { it.lastModified() }
            var total = 0L
            files.forEachIndexed { i, thumbnail ->
                total += thumbnail.length()
                if (i >= 32 || total > MAX_CACHE_BYTES) thumbnail.delete()
            }
        } catch (_: IOException) {
            // The disk cache is an enhancement, never a playback or library dependency.
        } catch (_: RuntimeException) {
        }
    }

    private class FetchGate {
        var users = 0
        var image: Bitmap? = null
        var failed = false
    }

    internal companion object {
        private val fetchGates = mutableMapOf<String, FetchGate>()
        private const val MEDIA_EDGE = 256
        private const val MAX_DIMENSION = 4096
        private const val SAMPLE_EDGE = 768
        private const val MAX_CACHE_FILE = 3 * 1024 * 1024
        private const val MAX_CACHE_BYTES = 16L * 1024 * 1024
        private val allowed = setOf("image/jpeg", "image/png", "image/webp")
        private val diskLock = Any()
        private val cachedFile = Regex("[0-9a-f]{64}\\.png")

        internal fun mediaBitmap(image: Bitmap): Bitmap? = try {
            val edge = maxOf(image.width, image.height)
            val scaled = if (edge <= MEDIA_EDGE) image else Bitmap.createScaledBitmap(image,
                maxOf(1, image.width * MEDIA_EDGE / edge), maxOf(1, image.height * MEDIA_EDGE / edge), true)
            if (scaled.config == Bitmap.Config.ARGB_8888) scaled
            else scaled.copy(Bitmap.Config.ARGB_8888, false)
        } catch (_: RuntimeException) { null }

        fun decode(bytes: ByteArray): Bitmap? {
            if (bytes.isEmpty() || bytes.size > MAX_ARTWORK_BYTES) return null
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
            if (options.outMimeType !in allowed || options.outWidth !in 16..MAX_DIMENSION ||
                options.outHeight !in 16..MAX_DIMENSION) return null
            var sample = 1
            val longest = maxOf(options.outWidth, options.outHeight)
            while ((longest + sample - 1) / sample > SAMPLE_EDGE) sample *= 2
            options.inJustDecodeBounds = false
            options.inSampleSize = sample
            options.inScaled = false
            return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)?.takeIf {
                it.width <= SAMPLE_EDGE && it.height <= SAMPLE_EDGE
            }
        }
    }
}
