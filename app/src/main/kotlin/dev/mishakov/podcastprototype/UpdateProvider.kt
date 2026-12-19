// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype

import android.content.ContentProvider
import android.content.ContentValues
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.File
import java.io.FileNotFoundException

/** One read-only grant to the system installer, never the entire cache. */
class UpdateProvider : ContentProvider() {
    override fun onCreate() = true

    private fun checked(uri: Uri): File {
        val app = requireNotNull(context)
        val name = uri.lastPathSegment ?: throw FileNotFoundException()
        val dir = ApkUpdate.directory(app).canonicalFile
        val file = File(dir, name)
        if (uri.authority != app.packageName + ".updates" || uri.encodedPath != "/$name" ||
            !Regex("verified-[0-9a-f]{64}\\.apk").matches(name) || file.canonicalFile.parentFile != dir ||
            !file.isFile) throw FileNotFoundException()
        return file
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw FileNotFoundException()
        return ParcelFileDescriptor.open(checked(uri), ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun getType(uri: Uri) = ApkUpdate.MIME
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                       selectionArgs: Array<out String>?, sortOrder: String?): MatrixCursor {
        val file = checked(uri)
        val values = mapOf(OpenableColumns.DISPLAY_NAME to "Castflow.apk", OpenableColumns.SIZE to file.length())
        val columns = projection?.filter { it in values } ?: values.keys.toList()
        return MatrixCursor(columns.toTypedArray(), 1).apply { addRow(columns.map { values[it] }) }
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException()
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException()
    override fun update(uri: Uri, values: ContentValues?, selection: String?,
                        selectionArgs: Array<out String>?): Int = throw UnsupportedOperationException()
}
