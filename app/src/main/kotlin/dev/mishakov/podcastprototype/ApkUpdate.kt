// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import javax.net.ssl.HttpsURLConnection

internal object ApkUpdate {
    const val PACKAGE = "dev.mishakov.awesomecast"
    const val MIME = "application/vnd.android.package-archive"
    const val SETTINGS = 8121
    const val INSTALL = 8122
    private val hosts = setOf("github.com", "release-assets.githubusercontent.com", "objects.githubusercontent.com")
    private val hex = "0123456789abcdef"

    fun directory(context: Context) = File(context.cacheDir, "castflow-updates")

    fun verifyBytes(input: InputStream, apk: UpdateCheck.Apk, write: (ByteArray, Int) -> Unit) {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(32 * 1024)
        var size = 0L
        while (true) {
            if (Thread.currentThread().isInterrupted) throw InterruptedIOException()
            val count = input.read(buffer)
            if (count < 0) break
            size += count
            require(size <= apk.size)
            digest.update(buffer, 0, count)
            write(buffer, count)
        }
        val hash = buildString {
            digest.digest().forEach {
                append(hex[(it.toInt() and 255) ushr 4])
                append(hex[it.toInt() and 15])
            }
        }
        require(size == apk.size && hash == apk.sha256)
    }

    fun fetch(apk: UpdateCheck.Apk, destination: File, progress: (Int) -> Unit,
              connect: (URL) -> HttpURLConnection = { it.openConnection() as HttpsURLConnection }) {
        var url = URL(apk.url)
        val start = System.nanoTime()
        repeat(6) {
            if (Thread.currentThread().isInterrupted) throw InterruptedIOException()
            require(url.protocol == "https" && url.host in hosts && url.userInfo == null &&
                url.port in listOf(-1, 443) && url.ref == null && '\\' !in url.toString())
            val connection = connect(url)
            try {
                connection.instanceFollowRedirects = false
                connection.connectTimeout = 10_000
                connection.readTimeout = 15_000
                connection.useCaches = false
                connection.setRequestProperty("Accept-Encoding", "identity")
                when (connection.responseCode) {
                    301, 302, 303, 307, 308 -> url = URL(url, requireNotNull(connection.getHeaderField("Location")))
                    200 -> {
                        require(connection.contentLengthLong.let { it == -1L || it == apk.size })
                        var total = 0L
                        var last = -1
                        connection.inputStream.use { input ->
                            destination.outputStream().use { output ->
                                verifyBytes(input, apk) { bytes, count ->
                                    if (System.nanoTime() - start > 300_000_000_000L) throw IOException()
                                    output.write(bytes, 0, count)
                                    total += count
                                    val percent = (total * 100 / apk.size).toInt()
                                    if (percent != last) progress(percent)
                                    last = percent
                                }
                            }
                        }
                        return
                    }
                    else -> throw IOException()
                }
            } finally { connection.disconnect() }
        }
        throw IOException()
    }

    @Suppress("DEPRECATION")
    private fun codes(info: PackageInfo) =
        if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()

    @Suppress("DEPRECATION")
    private fun signers(info: PackageInfo) =
        (if (Build.VERSION.SDK_INT >= 28) info.signingInfo?.apkContentsSigners else info.signatures)
            .orEmpty().toSet()

    fun verifyIdentity(installed: PackageInfo, incoming: PackageInfo, apk: UpdateCheck.Apk,
                       includeBeta: Boolean = false) {
        require(installed.packageName == PACKAGE && incoming.packageName == PACKAGE)
        require(incoming.versionName == apk.version && UpdateCheck.isUpgrade(
            installed.versionName.orEmpty(), apk.version, includeBeta))
        require(codes(incoming) > codes(installed))
        val current = signers(installed)
        require(current.isNotEmpty() && signers(incoming) == current)
    }

    @Suppress("DEPRECATION")
    private fun identity(context: Context, file: File, apk: UpdateCheck.Apk) {
        val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES
            else PackageManager.GET_SIGNATURES
        val pm = context.packageManager
        verifyIdentity(pm.getPackageInfo(context.packageName, flags),
            requireNotNull(pm.getPackageArchiveInfo(file.absolutePath, flags)), apk, UpdatePreferences(context).includeBeta)
    }

    fun download(context: Context, apk: UpdateCheck.Apk, progress: (Int) -> Unit,
                 connect: (URL) -> HttpURLConnection = { it.openConnection() as HttpsURLConnection }): File {
        val preferences = UpdatePreferences(context)
        val installed = context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty()
        require(UpdateCheck.isUpgrade(installed, apk.version, preferences.includeBeta))
        val dir = directory(context)
        if (!dir.isDirectory && !dir.mkdirs()) throw IOException()
        val cutoff = System.currentTimeMillis() - 24 * 60 * 60 * 1000L
        dir.listFiles()?.filter { it.lastModified() < cutoff }?.forEach { it.delete() }
        val temp = File.createTempFile("partial-", ".apk", dir)
        try {
            fetch(apk, temp, progress) { url ->
                require(UpdateCheck.isUpgrade(installed, apk.version, preferences.includeBeta))
                connect(url)
            }
            identity(context, temp, apk)
            if (Thread.currentThread().isInterrupted) throw InterruptedIOException()
            val file = File(dir, "verified-${apk.sha256}.apk")
            if (!temp.renameTo(file)) throw IOException()
            return file
        } finally { temp.delete() }
    }

    fun allowed(context: Context) = context.packageManager.canRequestPackageInstalls()
    fun permission(context: Context) = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
        Uri.fromParts("package", context.packageName, null))

    @Suppress("DEPRECATION")
    fun installer(activity: Activity, file: File, apk: UpdateCheck.Apk): Intent {
        require(allowed(activity))
        require(file.canonicalFile == File(directory(activity).canonicalFile, "verified-${apk.sha256}.apk"))
        file.inputStream().use { verifyBytes(it, apk) { _, _ -> } }
        identity(activity, file, apk)
        val uri = Uri.Builder().scheme("content").authority(activity.packageName + ".updates")
            .appendPath(file.name).build()
        val intent = Intent(Intent.ACTION_INSTALL_PACKAGE).setDataAndType(uri, MIME)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION).putExtra(Intent.EXTRA_RETURN_RESULT, true)
        val target = requireNotNull(activity.packageManager.resolveActivity(intent,
            PackageManager.MATCH_DEFAULT_ONLY or PackageManager.MATCH_SYSTEM_ONLY)?.activityInfo)
        require(target.applicationInfo.flags and
            (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0)
        return intent.setClassName(target.packageName, target.name)
    }
}
