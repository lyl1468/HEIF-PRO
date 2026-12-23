package com.heifviewer.ui

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaScannerConnection
import android.net.Uri
import com.heifviewer.HeifLoader
import com.heifviewer.ui.viewer.FujiLuts
import com.heifviewer.ui.viewer.ToneGrading
import com.heifviewer.ui.viewer.ToneSettings
import com.heifviewer.ui.viewer.UltraHdr
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream

/**
 * 「导出 JPG / HDR」：把一批照片 / 视频输出到指定文件夹。
 *
 * - 照片：HDR 源（HLG/PQ 或增益图）输出 Ultra HDR JPEG；其余输出普通 JPG（质量 95）。
 * - 视频：保持原文件直接复制。
 * - 先写 `.tmp` 再改名；取消时删掉当前临时文件，已完成的文件保留。
 */
object MediaExport {

    const val OK = 0
    const val FAILED = 1
    const val CANCELLED = 2

    fun export(
        context: Context,
        uri: Uri,
        name: String,
        isVideo: Boolean,
        targetDir: File,
        cancelled: () -> Boolean
    ): Int {
        if (cancelled()) return CANCELLED
        var tmp: File? = null
        return try {
            if (!targetDir.exists() && !targetDir.mkdirs()) return FAILED
            if (!targetDir.isDirectory) return FAILED
            val dot = name.lastIndexOf('.')
            val stem = if (dot > 0) name.substring(0, dot) else name
            val srcExt = if (dot > 0) name.substring(dot + 1) else if (isVideo) "mp4" else "jpg"
            val out = uniqueOut(targetDir, stem, if (isVideo) srcExt else "jpg")
            val t = File(targetDir, out.name + ".tmp")
            tmp = t
            val isJpegSource = !isVideo && (name.endsWith(".jpg", ignoreCase = true) ||
                name.endsWith(".jpeg", ignoreCase = true))
            val result = if (isVideo || isJpegSource) {
                // 视频原样复制；JPG/Ultra HDR JPG 也直接复制：不重编码既保留原始增益图与画质，
                // 又避免把 7680×4320 的大疆 HDR 图重新解成 F16 再编码一次
                exportVideo(context, uri, t, out, cancelled)
            } else {
                exportPhoto(context, uri, t, out, cancelled)
            }
            if (result == OK) {
                MediaScannerConnection.scanFile(
                    context, arrayOf(out.absolutePath),
                    if (isVideo) null else arrayOf("image/jpeg"), null
                )
            }
            result
        } catch (t: Throwable) {
            android.util.Log.w("MediaExport", "export failed: $name ${t.javaClass.simpleName} ${t.message}", t)
            FAILED
        } finally {
            tmp?.let { if (it.exists()) it.delete() }
        }
    }

    private fun exportVideo(
        context: Context,
        uri: Uri,
        tmp: File,
        out: File,
        cancelled: () -> Boolean
    ): Int {
        val input = openSource(context, uri) ?: return FAILED
        try {
            input.use { ins ->
                FileOutputStream(tmp).buffered().use { os ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        if (cancelled()) return CANCELLED
                        val n = ins.read(buf)
                        if (n < 0) break
                        os.write(buf, 0, n)
                    }
                    os.flush()
                }
            }
            if (cancelled()) return CANCELLED
            if (tmp.length() <= 0L) return FAILED
            if (!tmp.renameTo(out)) return FAILED
            return OK
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    private fun exportPhoto(
        context: Context,
        uri: Uri,
        tmp: File,
        out: File,
        cancelled: () -> Boolean
    ): Int {
        if (cancelled()) return CANCELLED
        HeifLoader.prepareForExport()
        val size = HeifLoader.originalUprightSize(context, uri) ?: return FAILED
        val maxDim = maxOf(size[0], size[1]).coerceAtLeast(1)

        val srcHlg = runCatching { HeifLoader.isHdrTransfer(context, uri) }.getOrDefault(false)
        val srcGain = !srcHlg && runCatching { HeifLoader.isGainMapHdr(context, uri) }.getOrDefault(false)
        var hdrBytes: ByteArray? = null
        if (srcHlg || srcGain) {
            try {
                if (srcHlg) {
                    val exp = ToneGrading.exportHdrFromHeif(context, uri, FujiLuts.GAMUT_F, ToneSettings(), cancelled)
                    if (exp != null) {
                        try {
                            hdrBytes = UltraHdr.encode(exp.base, exp.gain, exp.gainMaxLog)
                        } finally {
                            exp.base.takeIf { !it.isRecycled }?.recycle()
                            exp.gain.takeIf { !it.isRecycled }?.recycle()
                        }
                    }
                } else {
                    var f16: Bitmap? = null
                    try {
                        val g = HeifLoader.decodeFilterGainLinear(context, uri, maxDim, cancelled)
                        f16 = g?.bitmap
                        val gamut = g?.gamut ?: FujiLuts.GAMUT_709
                        val src = f16
                        if (src != null) {
                            f16 = null
                            if (cancelled()) {
                                src.takeIf { !it.isRecycled }?.recycle()
                                return CANCELLED
                            }
                            val exp = ToneGrading.exportHdr(src, gamut, ToneSettings(), cancelled = cancelled)
                            if (exp != null) {
                                try {
                                    hdrBytes = UltraHdr.encode(exp.base, exp.gain, exp.gainMaxLog)
                                } finally {
                                    exp.base.takeIf { !it.isRecycled }?.recycle()
                                    exp.gain.takeIf { !it.isRecycled }?.recycle()
                                }
                            }
                        }
                    } finally {
                        f16?.takeIf { !it.isRecycled }?.recycle()
                    }
                }
            } catch (t: Throwable) {
                android.util.Log.w("MediaExport", "hdr export failed: ${t.javaClass.simpleName} ${t.message}", t)
            }
        }
        if (cancelled()) return CANCELLED

        val bytes = hdrBytes
        if (bytes != null) {
            val wrote = writeBytes(tmp, bytes, cancelled)
            if (wrote != OK) return wrote
        } else {
            var full: Bitmap? = null
            try {
                full = HeifLoader.decodeFilterSdrBase(context, uri, maxDim) ?: return FAILED
                if (cancelled()) return CANCELLED
                var ok = false
                FileOutputStream(tmp).buffered().use { os ->
                    ok = full!!.compress(Bitmap.CompressFormat.JPEG, 95, os)
                    os.flush()
                }
                if (!ok) return FAILED
            } finally {
                full?.takeIf { !it.isRecycled }?.recycle()
            }
        }
        if (cancelled()) return CANCELLED
        if (tmp.length() <= 0L) return FAILED
        if (!tmp.renameTo(out)) return FAILED
        return OK
    }

    private fun writeBytes(tmp: File, bytes: ByteArray, cancelled: () -> Boolean): Int {
        FileOutputStream(tmp).buffered().use { os ->
            var off = 0
            while (off < bytes.size) {
                if (cancelled()) return CANCELLED
                val n = minOf(64 * 1024, bytes.size - off)
                os.write(bytes, off, n)
                off += n
            }
            os.flush()
        }
        return if (cancelled()) CANCELLED else OK
    }

    private fun openSource(context: Context, uri: Uri): InputStream? = runCatching {
        if (uri.scheme == "file" || uri.scheme == null) {
            val p = uri.path ?: return null
            FileInputStream(File(p))
        } else {
            context.contentResolver.openInputStream(uri)
        }
    }.getOrNull()

    private fun uniqueOut(dir: File, stem: String, ext: String): File {
        val first = File(dir, "$stem.$ext")
        if (!first.exists()) return first
        var n = 2
        while (n < 10000) {
            val f = File(dir, "${stem}_$n.$ext")
            if (!f.exists()) return f
            n++
        }
        return File(dir, "${stem}_${System.currentTimeMillis()}.$ext")
    }
}