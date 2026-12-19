// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import javax.net.ssl.HttpsURLConnection
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener

/** A bounded, explicit read of the public Castflow release list. No APK is fetched here. */
internal object UpdateCheck {
    const val RELEASES = "https://github.com/mishakov1c/cast-flow/releases"
    internal const val STATIC = "https://raw.githubusercontent.com/mishakov1c/cast-flow/build-status/releases.json"
    private const val API = "https://api.github.com/repos/mishakov1c/cast-flow/releases"
    private const val MAX_PAGES = 4
    private const val PAGE_SIZE = 30
    private const val PAGE_BYTES = 512 * 1024
    private const val TOTAL_MILLIS = 12_000L
    private const val IO_MILLIS = 5_000
    private val nextLink = Regex("""(?:^|,)\s*<[^>]+>\s*;\s*rel="next"(?:,|$)""")
    private val versionTag = Regex(
        """v?(0|[1-9][0-9]{0,8})\.(0|[1-9][0-9]{0,8})\.(0|[1-9][0-9]{0,8})(?:-beta\.([1-9][0-9]{0,8}))?"""
    )

    sealed interface Result {
        data class Available(val version: String, val releaseUrl: String, val apk: Apk?) : Result
        data class Current(val published: String, val installedAhead: Boolean) : Result
        data object NoRelease : Result
        data class Error(val reason: Reason) : Result
    }

    enum class Reason { NETWORK, TIMEOUT, RATE_LIMIT, HTTP, RESPONSE, UNSUPPORTED_VERSION }

    private data class Version(val major: Int, val minor: Int, val patch: Int, val beta: Int?) : Comparable<Version> {
        override fun compareTo(other: Version) =
            compareValuesBy(this, other, Version::major, Version::minor, Version::patch, { it.beta ?: Int.MAX_VALUE })

        override fun toString() = "$major.$minor.$patch" + (beta?.let { "-beta.$it" } ?: "")
    }

    data class Apk(val version: String, val tag: String, val url: String, val size: Long, val sha256: String) {
        init {
            require(UpdateCheck.version(tag)?.toString() == version)
            val name = "Castflow-$version.apk"
            val base = "$RELEASES/download/$tag/"
            require(url == base + name || version == "0.2.0-beta.1" && url == base + "AwesomeCast-$version.apk")
            require(size in 1..64L * 1024 * 1024 && Regex("[0-9a-f]{64}").matches(sha256))
        }
    }

    fun isUpgrade(installed: String, target: String, includeBeta: Boolean = false): Boolean {
        val current = version(installed) ?: return false
        val next = version(target) ?: return false
        return next > current && (includeBeta || next.beta == null)
    }

    private data class Release(val version: Version, val tag: String, val apk: Apk?) {
        val url get() = "$RELEASES/tag/$tag"
    }

    private fun version(raw: String): Version? {
        val parts = versionTag.matchEntire(raw)?.groupValues ?: return null
        return Version(parts[1].toInt(), parts[2].toInt(), parts[3].toInt(), parts[4].toIntOrNull())
    }

    private fun release(item: JSONObject, includeBeta: Boolean): Release? {
        val tag = item.opt("tag_name") as? String ?: return null
        val v = version(tag) ?: return null
        val prerelease = item.opt("prerelease") as? Boolean ?: return null
        if (item.opt("draft") != false || prerelease != (v.beta != null) || prerelease && !includeBeta) return null
        val assets = item.optJSONArray("assets")
        val names = if (v.toString() == "0.2.0-beta.1") listOf("AwesomeCast-$v.apk", "Castflow-$v.apk")
            else listOf("Castflow-$v.apk")
        val apk = (0 until (assets?.length() ?: 0)).mapNotNull { index ->
            val asset = assets?.optJSONObject(index) ?: return@mapNotNull null
            val name = asset.opt("name") as? String ?: return@mapNotNull null
            if (name !in names || asset.opt("state") != "uploaded") return@mapNotNull null
            val size = when (val value = asset.opt("size")) {
                is Long -> value
                is Int -> value.toLong()
                else -> return@mapNotNull null
            }
            val digest = asset.opt("digest") as? String ?: return@mapNotNull null
            if (!digest.startsWith("sha256:")) return@mapNotNull null
            try {
                Apk(v.toString(), tag, asset.optString("browser_download_url"), size, digest.substring(7))
            } catch (_: IllegalArgumentException) { null }
        }.singleOrNull()
        return Release(v, tag, apk)
    }

    private class InvalidResponse : IOException()

    private fun timeLeft(deadline: Long): Int {
        val millis = (deadline - System.nanoTime()) / 1_000_000
        if (millis <= 0 || Thread.currentThread().isInterrupted) throw SocketTimeoutException()
        return minOf(millis, IO_MILLIS.toLong()).toInt()
    }

    private fun jsonResponse(connection: HttpURLConnection, deadline: Long): Any {
        if (connection.contentLengthLong > PAGE_BYTES) throw InvalidResponse()
        val bytes = ByteArrayOutputStream(8192)
        connection.inputStream.use { input ->
            val buffer = ByteArray(8192)
            while (true) {
                timeLeft(deadline)
                val read = input.read(buffer)
                if (read == -1) break
                if (read > PAGE_BYTES - bytes.size()) throw InvalidResponse()
                bytes.write(buffer, 0, read)
            }
        }
        timeLeft(deadline)
        val source = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes.toByteArray())).toString()
        if ('\u0000' in source) throw InvalidResponse()
        val json = JSONTokener(source)
        val value = json.nextValue()
        if (json.nextClean() != '\u0000') throw InvalidResponse()
        return value
    }

    internal fun check(
        installed: String,
        includeBeta: Boolean = false,
        connect: (URL) -> HttpURLConnection = { it.openConnection() as HttpsURLConnection },
    ): Result {
        val current = version(installed) ?: return Result.Error(Reason.UNSUPPORTED_VERSION)
        val deadline = System.nanoTime() + 4_000_000_000L
        val result = try {
            val connection = connect(URL(STATIC))
            try {
                connection.requestMethod = "GET"
                connection.connectTimeout = timeLeft(deadline)
                connection.readTimeout = timeLeft(deadline)
                connection.useCaches = false
                connection.instanceFollowRedirects = false
                connection.setRequestProperty("Accept", "application/json")
                if (connection.responseCode != 200) throw InvalidResponse()
                val feed = jsonResponse(connection, deadline) as? JSONObject ?: throw InvalidResponse()
                if (feed.opt("schemaVersion") != 1 || feed.opt("repository") != "mishakov1c/cast-flow")
                    throw InvalidResponse()
                val releases = feed.optJSONArray("releases") ?: throw InvalidResponse()
                if (releases.length() !in 1..PAGE_SIZE) throw InvalidResponse()
                val trusted = (0 until releases.length()).map {
                    val item = releases.optJSONObject(it) ?: throw InvalidResponse()
                    release(item, includeBeta = true)?.takeIf { it.apk != null } ?: throw InvalidResponse()
                }
                val best = trusted.filter { includeBeta || it.version.beta == null }
                    .maxByOrNull { it.version }
                if (best == null) Result.NoRelease
                else if (best.version > current) Result.Available(best.version.toString(), best.url, best.apk)
                else Result.Current(best.version.toString(), current > best.version)
            } finally {
                connection.disconnect()
            }
        } catch (_: IOException) {
            null
        } catch (_: JSONException) {
            null
        }
        return result ?: checkGitHub(installed, includeBeta, connect)
    }

    internal fun checkGitHub(
        installed: String,
        includeBeta: Boolean = false,
        connect: (URL) -> HttpURLConnection = { it.openConnection() as HttpsURLConnection },
    ): Result {
        val current = version(installed) ?: return Result.Error(Reason.UNSUPPORTED_VERSION)
        val deadline = System.nanoTime() + TOTAL_MILLIS * 1_000_000
        var best: Release? = null
        try {
            for (page in 1..MAX_PAGES) {
                val timeout = timeLeft(deadline)
                // Follow GitHub's pagination flag, not any URL received in Link.
                val connection = connect(URL("$API?per_page=$PAGE_SIZE&page=$page"))
                try {
                    connection.requestMethod = "GET"
                    connection.connectTimeout = timeout
                    connection.readTimeout = timeout
                    connection.useCaches = false
                    connection.instanceFollowRedirects = false
                    connection.setRequestProperty("Accept", "application/vnd.github+json")
                    connection.setRequestProperty("X-GitHub-Api-Version", "2026-03-10")
                    connection.setRequestProperty("User-Agent", "Castflow")
                    val status = connection.responseCode
                    if (status != 200) {
                        val limited = status == 429 || status == 403 &&
                            (connection.getHeaderField("X-RateLimit-Remaining") == "0" ||
                                !connection.getHeaderField("Retry-After").isNullOrEmpty())
                        return Result.Error(if (limited) Reason.RATE_LIMIT else Reason.HTTP)
                    }
                    val releases = jsonResponse(connection, deadline) as? JSONArray ?: throw InvalidResponse()
                    if (releases.length() > PAGE_SIZE) throw InvalidResponse()
                    for (index in 0 until releases.length()) {
                        val picked = release(releases.optJSONObject(index) ?: throw InvalidResponse(),
                            includeBeta = includeBeta) ?: continue
                        val previous = best
                        if (previous == null || picked.version > previous.version ||
                            picked.version == previous.version && previous.apk == null && picked.apk != null
                        ) best = picked
                    }
                    val hasNext = connection.getHeaderField("Link")?.let(nextLink::containsMatchIn) ?: false
                    if (!hasNext) {
                        val latest = best ?: return Result.NoRelease
                        return if (latest.version > current) Result.Available(latest.version.toString(), latest.url, latest.apk)
                        else Result.Current(latest.version.toString(), current > latest.version)
                    }
                } finally {
                    connection.disconnect()
                }
            }
        } catch (_: InvalidResponse) {
            return Result.Error(Reason.RESPONSE)
        } catch (_: CharacterCodingException) {
            return Result.Error(Reason.RESPONSE)
        } catch (_: JSONException) {
            return Result.Error(Reason.RESPONSE)
        } catch (_: SocketTimeoutException) {
            return Result.Error(Reason.TIMEOUT)
        } catch (_: IOException) {
            return Result.Error(Reason.NETWORK)
        }
        // Never claim that the installed version is current after an incomplete scan.
        return Result.Error(Reason.RESPONSE)
    }
}
