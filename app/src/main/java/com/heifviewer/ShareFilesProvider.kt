package com.heifviewer

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.File

/**
 * 分享用的只读出口，只办一件事：把一个绝对路径变成"别人能读的 content://"。
 *
 * 为什么要它：照片是直接走文件系统扫出来的，URI 是 `file://`；而 Android 7 起
 * `file://` 塞进 ACTION_SEND 会抛 FileUriExposedException。这套代码没有任何
 * androidx 依赖（也就没有 FileProvider），所以自己写一个最小实现：
 *
 *   content://com.heifviewer.share/f?p=<urlencode 后的绝对路径>
 *
 * 只读、只认已存在的文件；权限不靠 authority 放开（exported=false），而是由查看器
 * 每次分享时对本条 URI 现授 `FLAG_GRANT_READ_URI_PERMISSION`，用完即止。
 */
class ShareFilesProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    override fun getType(uri: Uri): String? {
        val path = uri.getQueryParameter("p") ?: return null
        val ext = File(path).name.substringAfterLast('.', "").lowercase()
        return when (ext) {
            "hif", "heic", "heif" -> "image/heic"
            "png" -> "image/png"
            "webp" -> "image/webp"
            "jpg", "jpeg" -> "image/jpeg"
            "mp4", "m4v" -> "video/mp4"
            "mov" -> "video/quicktime"
            "mkv" -> "video/x-matroska"
            "webm" -> "video/webm"
            "apk" -> "application/vnd.android.package-archive"
            else -> "application/octet-stream"
        }
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
        val path = uri.getQueryParameter("p") ?: return null
        val f = File(path)
        if (!f.isFile) return null
        if (mode == "r" && !f.canRead()) return null
        return runCatching {
            ParcelFileDescriptor.open(f, ParcelFileDescriptor.parseMode(mode))
        }.getOrNull()
    }

    override fun query(
        uri: Uri, projection: Array<out String>?, selection: String?,
        selectionArgs: Array<out String>?, sortOrder: String?
    ): Cursor? {
        val path = uri.getQueryParameter("p") ?: return null
        val f = File(path)
        if (!f.isFile) return null
        val cols = projection?.takeIf { it.isNotEmpty() } ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        val cursor = MatrixCursor(cols)
        val row = arrayOfNulls<Any>(cols.size)
        for (i in cols.indices) {
            row[i] = when (cols[i]) {
                OpenableColumns.DISPLAY_NAME -> f.name
                OpenableColumns.SIZE -> f.length()
                else -> null
            }
        }
        cursor.addRow(row)
        return cursor
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(
        uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?
    ): Int = 0
}