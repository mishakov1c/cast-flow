// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URL
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream
import java.util.zip.ZipException

/** User-requested feed, audio and visible artwork reads. */
class Transport(private val connector: Connector = Connector { openPublic(it) }) {
    fun interface Connector {
        @Throws(IOException::class)
        fun connect(url: URL): HttpURLConnection
    }

    private companion object {
        const val RANGE_BYTES = 1_048_576L
        val redirects = setOf(301, 302, 303, 307, 308)
        val interval = Regex("bytes (\\d+)-(\\d+)/(\\d+|\\*)", RegexOption.IGNORE_CASE)
        val binaryTypes = setOf("application/octet-stream", "binary/octet-stream", "application/ogg", "video/mp4")
        val artworkTypes = setOf("image/jpeg", "image/png", "image/webp", "application/octet-stream", "binary/octet-stream")

        fun openPublic(url: URL): HttpURLConnection {
            // System proxy connections resolve the target on the proxy. For a
            // direct connection, do not accept hosts in private networks.
            val proxy = ProxySelector.getDefault()?.select(URI.create(url.toString()))?.firstOrNull()
            if (proxy == null || proxy.type() == Proxy.Type.DIRECT) {
                for (ip in InetAddress.getAllByName(url.host)) {
                    val addr = ip.address
                    if (ip.isLoopbackAddress || ip.isSiteLocalAddress || ip.isLinkLocalAddress ||
                        ip.isAnyLocalAddress || ip.isMulticastAddress ||
                        (addr.size == 16 && (addr[0].toInt() and 0xfe) == 0xfc)
                    ) throw Problem(Problem.LINK)
                }
            }
            return url.openConnection() as HttpURLConnection
        }

        fun timeLeft(end: Long) {
            if (Thread.currentThread().isInterrupted) throw InterruptedIOException()
            if (System.nanoTime() - end >= 0) throw SocketTimeoutException()
        }

        fun response(status: Int, media: Boolean) = Problem(when (status) {
            401, 403 -> "Сервер закрыл доступ. Проверьте, что ссылка открыта для прослушивания."
            404, 410 -> if (media) "Выпуск больше не доступен." else "Лента не найдена. Проверьте ссылку."
            429 -> "Сервер просит подождать. Повторите позже."
            else -> "Сервер вернул ошибку. Попробуйте позже."
        })
    }

    /** Optional, non-executable artwork; the caller validates pixel bounds and format before decoding. */
    @Throws(IOException::class)
    internal fun artwork(value: String): ByteArray {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(12)
        val conn = open(value, -1, end, artwork = true)
        try {
            if (conn.responseCode != 200) throw IOException()
            val mime = conn.contentType?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT)
            if (!mime.isNullOrEmpty() && mime !in artworkTypes) throw IOException()
            val encoding = conn.contentEncoding
            if (!encoding.isNullOrEmpty() && !encoding.equals("identity", true)) throw IOException()
            val expected = conn.contentLengthLong
            if (expected == 0L || expected > MAX_ARTWORK_BYTES) throw Problem(Problem.LIMIT)
            return conn.inputStream.use { input ->
                val bytes = ByteArrayOutputStream()
                val buffer = ByteArray(16_384)
                while (true) {
                    timeLeft(end)
                    val n = input.read(buffer)
                    timeLeft(end)
                    if (n < 0) break
                    if (n == 0 || n > MAX_ARTWORK_BYTES - bytes.size()) throw Problem(Problem.LIMIT)
                    bytes.write(buffer, 0, n)
                }
                if (bytes.size() == 0 || expected >= 0 && expected != bytes.size().toLong()) throw IOException()
                bytes.toByteArray()
            }
        } finally {
            conn.disconnect()
        }
    }

    @Throws(IOException::class)
    fun feed(value: String): Podcast = feedWhile(value, { true }, { true })

    internal fun feedWhile(value: String, active: () -> Boolean, networkAllowed: () -> Boolean): Podcast =
        requireNotNull(refreshFeed(value, null, active, networkAllowed).show)

    internal fun refreshFeed(value: String, validator: FeedValidator?, active: () -> Boolean,
                             networkAllowed: () -> Boolean = { true }, limits: RefreshLimits? = null,
                             cancellation: RefreshCancellation? = null): FeedRead {
        return readFeed(value, validator, active, networkAllowed, limits, cancellation, true)
    }

    private fun readFeed(value: String, validator: FeedValidator?, active: () -> Boolean,
                         networkAllowed: () -> Boolean, limits: RefreshLimits?, cancellation: RefreshCancellation?, retry: Boolean): FeedRead {
        val source = Link.https(value)
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(35)
        var permanentAlias: String? = null
        var endpoint = source
        var sent = false
        var release: (() -> Unit)? = null
        val conn = open(source, -1L, end, canceled = { !active() || !networkAllowed() },
            finalPermanentAlias = { permanentAlias = it }, feedHeaders = { target, connection ->
                endpoint = target
                sent = validator?.takeIf { it.endpoint == target && it.usable }?.let {
                    it.etag?.let { tag -> connection.setRequestProperty("If-None-Match", tag) }
                    it.modified?.let { date -> connection.setRequestProperty("If-Modified-Since", date) }
                    true
                } ?: false
            }, acquire = { target -> limits?.acquire(target)?.also { release = it } },
            release = { release?.invoke(); release = null }, cancellation = cancellation)
        try {
            val status = conn.responseCode
            if (!active() || !networkAllowed()) throw InterruptedIOException()
            if (status == 304) {
                if (sent && validator != null &&
                    (conn.getHeaderField("ETag") == null || validator.etag == null || conn.getHeaderField("ETag") == validator.etag))
                    return FeedRead(null, validator)
                if (!retry) throw response(status, false)
                cancellation?.finished(conn)
                try { conn.disconnect() } finally { release?.invoke(); release = null }
                return readFeed(value, null, active, networkAllowed, limits, cancellation, false)
            }
            if (status != 200) throw response(status, false)
            if (conn.contentLengthLong > Rss.MAX_BYTES) throw Problem(Problem.LIMIT)
            if (conn.contentType?.startsWith("text/html", true) == true) throw Problem(Problem.FORMAT)
            val check = {
                timeLeft(end)
                if (!active() || !networkAllowed()) throw InterruptedIOException()
            }
            check()
            val show = conn.inputStream.use { raw ->
                try {
                    when (conn.contentEncoding?.trim()?.lowercase(Locale.ROOT)) {
                        "gzip" -> GZIPInputStream(RssInput(raw, check)).use { Rss.parse(source, it, check) }
                        null, "", "identity" -> Rss.parse(source, raw, check)
                        else -> throw Problem(Problem.XML)
                    }
                } catch (_: ZipException) {
                    throw Problem(Problem.XML)
                } catch (_: EOFException) {
                    throw Problem(Problem.XML)
                }
            }.also { it.confirmedRssAlias = permanentAlias }
            check()
            fun header(name: String) = conn.getHeaderField(name)?.takeIf {
                it.isNotBlank() && it.length <= 4096 && it.none { c -> c < ' ' || c == '\u007f' }
            }
            val next = FeedValidator(endpoint, header("ETag"), header("Last-Modified"))
            val cacheControl = conn.getHeaderField("Cache-Control").orEmpty().split(',').map { it.trim().lowercase(Locale.ROOT) }
            return FeedRead(show, next.takeIf { it.usable && "no-store" !in cacheControl && conn.getHeaderField("Vary")?.trim() != "*" })
        } finally {
            cancellation?.finished(conn)
            try { conn.disconnect() } finally { release?.invoke() }
        }
    }

    private fun open(
        value: String, offset: Long, deadline: Long,
        download: Boolean = false, canceled: () -> Boolean = { false }, artwork: Boolean = false,
        finalPermanentAlias: ((String?) -> Unit)? = null,
        feedHeaders: ((String, HttpURLConnection) -> Unit)? = null,
        acquire: ((String) -> (() -> Unit)?)? = null, release: (() -> Unit)? = null,
        cancellation: RefreshCancellation? = null
    ): HttpURLConnection {
        var next = if (artwork) Link.artwork(value) else Link.https(value)
        var permanent = true
        repeat(if (artwork) 4 else 6) {
            timeLeft(deadline)
            if (canceled()) throw InterruptedIOException()
            acquire?.invoke(next)
            val conn = try {
                timeLeft(deadline)
                if (canceled()) throw InterruptedIOException()
                connector.connect(URI.create(next).toURL())
            }
                catch (e: Exception) { release?.invoke(); throw e }
            var keep = false
            try {
                cancellation?.register(conn)
                conn.instanceFollowRedirects = false
                conn.useCaches = false
                conn.connectTimeout = if (artwork) 4_000 else 10_000
                conn.readTimeout = if (artwork) 4_000 else 25_000
                conn.setRequestProperty("User-Agent", "Podcasts-RSS-Prototype/0.1")
                if (artwork) {
                    conn.setRequestProperty("Accept", "image/jpeg, image/png, image/webp, application/octet-stream;q=0.1")
                    conn.setRequestProperty("Accept-Encoding", "identity")
                } else if (offset >= 0 || download) {
                    conn.setRequestProperty("Accept-Encoding", "identity")
                    conn.setRequestProperty("Accept", "audio/*, application/octet-stream;q=0.8, */*;q=0.1")
                    if (offset >= 0) conn.setRequestProperty("Range", "bytes=$offset-" + (offset + RANGE_BYTES - 1))
                } else {
                    conn.setRequestProperty("Accept", "application/rss+xml, application/xml, text/xml;q=0.9, */*;q=0.1")
                    conn.setRequestProperty("Accept-Encoding", "gzip")
                    feedHeaders?.invoke(next, conn)
                }
                val status = conn.responseCode
                if (status !in redirects) {
                    keep = true
                    finalPermanentAlias?.invoke(next.takeIf { permanent && it != value })
                    return conn
                }
                permanent = permanent && status in setOf(301, 308)
                next = Link.redirected(next, conn.getHeaderField("Location"))
                if (artwork) next = Link.artwork(next)
            } finally {
                if (!keep) {
                    cancellation?.finished(conn)
                    try { conn.disconnect() } finally { release?.invoke() }
                }
            }
        }
        throw Problem("Слишком много перенаправлений. Проверьте ссылку.")
    }

    /** Full streamed transfer; the caller checks real storage before each write. No URL or header is exposed in status text. */
    @Throws(IOException::class)
    internal fun copyEpisode(
        source: String, output: OutputStream, canceled: () -> Boolean,
        beforeWrite: (Long, Long, Int) -> Unit = { _, _, _ -> },
        progress: (Long, Long) -> Unit
    ) {
        val end = System.nanoTime() + TimeUnit.MINUTES.toNanos(30)
        fun check() {
            timeLeft(end)
            if (canceled()) throw InterruptedIOException()
        }
        val conn = open(source, -1L, end, download = true, canceled = canceled)
        try {
            if (conn.responseCode != 200) throw response(conn.responseCode, true)
            val type = conn.contentType?.lowercase(Locale.ROOT)?.substringBefore(';')?.trim()
            if (type != null && type !in binaryTypes && !Link.playable(type, source)) throw Problem(Problem.AUDIO)
            val encoding = conn.contentEncoding
            if (!encoding.isNullOrEmpty() && !encoding.equals("identity", true)) throw IOException()
            val expected = conn.contentLengthLong
            if (expected == 0L) throw IOException()
            var bytes = 0L
            progress(bytes, expected)
            conn.inputStream.use { input ->
                val chunk = ByteArray(65_536)
                while (true) {
                    check()
                    val count = input.read(chunk)
                    check()
                    if (count < 0) break
                    if (count == 0) throw IOException()
                    if (bytes > Long.MAX_VALUE - count) throw IOException()
                    if (expected >= 0 && count.toLong() > expected - bytes) throw IOException()
                    beforeWrite(bytes, expected, count)
                    check()
                    output.write(chunk, 0, count)
                    bytes += count
                    progress(bytes, expected)
                }
            }
            if (bytes == 0L || expected >= 0 && bytes != expected) throw IOException()
        } finally {
            conn.disconnect()
        }
    }

    @Throws(IOException::class)
    fun audio(source: String): Audio {
        val audio = Audio(Link.https(source))
        try {
            audio.begin(0)
            return audio
        } catch (e: Exception) {
            audio.close()
            throw e
        }
    }

    /** Seekable source with one memory block. The decoder never receives a URL. */
    inner class Audio internal constructor(private val url: String) : Closeable {
        private var conn: HttpURLConnection? = null
        private var stream: InputStream? = null
        private var cursor = 0L
        private var partEnd = -1L
        @Volatile private var length = -1L
        private var closed = false
        private val block = ByteArray(65_536)
        private var blockStart = 0L
        private var blockSize = 0

        fun size() = length

        internal fun begin(at: Long) {
            finish()
            if (closed || at < 0 || at > Long.MAX_VALUE - RANGE_BYTES) throw IOException()
            val current = open(url, at, System.nanoTime() + TimeUnit.SECONDS.toNanos(30))
            conn = current
            val status = current.responseCode
            if (status != 200 && status != 206) throw response(status, true)
            current.contentType?.let {
                val type = it.lowercase(Locale.ROOT).substringBefore(';').trim()
                if (type !in binaryTypes && !Link.playable(type, url)) throw Problem(Problem.AUDIO)
            }
            val total: Long
            if (status == 206) {
                val range = current.getHeaderField("Content-Range").orEmpty().trim()
                val (start, end, size) = interval.matchEntire(range)?.destructured ?: throw IOException()
                if (start.toLongOrNull() != at) throw IOException()
                val last = end.toLongOrNull() ?: throw IOException()
                total = if (size == "*") -1L else size.toLongOrNull() ?: throw IOException()
                if (last < at || last == Long.MAX_VALUE || (total >= 0 && last >= total)) throw IOException()
                partEnd = last + 1
            } else {
                total = current.contentLengthLong
                partEnd = total
            }
            if (total == 0L || (total >= 0 && length >= 0 && total != length)) throw IOException()
            if (total >= 0) length = total
            val input = current.inputStream
            stream = input
            cursor = if (status == 206) at else 0L
            // Do not download an entire large episode to emulate a seek.
            if (cursor < at && at > 4L * 1024 * 1024) throw Problem("Сервер не поддерживает перемотку этого выпуска.")
            while (cursor < at) {
                val n = input.read(block, 0, minOf(block.size.toLong(), at - cursor).toInt())
                if (n <= 0) throw IOException()
                cursor += n
            }
        }

        @Synchronized
        @Throws(IOException::class)
        fun readAt(at: Long, output: ByteArray, offset: Int, count: Int): Int {
            if (count < 0 || at < 0 || offset < 0 || count > output.size - offset) throw IOException()
            if (count == 0) return 0
            if (closed || (length >= 0 && at >= length)) return -1
            if (at < blockStart || at >= blockStart + blockSize) {
                blockSize = 0
                if (at != cursor || (partEnd >= 0 && cursor >= partEnd)) begin(at)
                val capacity = if (partEnd < 0) block.size else minOf(block.size.toLong(), partEnd - cursor).toInt()
                val n = (stream ?: throw IOException()).read(block, 0, capacity)
                if (n < 0) {
                    if (partEnd >= 0 && cursor < partEnd) throw IOException()
                    if (length < 0) length = cursor
                    return -1
                }
                if (n == 0) throw IOException()
                blockStart = cursor
                blockSize = n
                cursor += n
            }
            val start = (at - blockStart).toInt()
            val n = minOf(count, blockSize - start)
            block.copyInto(output, offset, start, start + n)
            return n
        }

        private fun finish() {
            conn?.disconnect()
            try {
                stream?.close()
            } catch (_: IOException) {
                // The connection was already discarded.
            }
            stream = null
            conn = null
        }

        @Synchronized
        override fun close() {
            closed = true
            finish()
        }
    }
}
