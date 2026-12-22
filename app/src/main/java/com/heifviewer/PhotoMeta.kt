package com.heifviewer

import android.content.Context
import android.media.ExifInterface
import android.net.Uri
import java.io.File
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 详情卡的元数据来源。
 *
 * 以前只有一条线：`HeifNative.metadata()`（libheif 读容器里的 EXIF）。
 * 问题是 libheif 根本不解 JPEG，也拿不到手机 HEIC 的 EXIF —— 于是除索尼 HIF 以外，
 * 标题退化成文件名、副标题只剩文件名、正文只剩几行容器参数。
 *
 * 这里用平台 `ExifInterface`（JPEG / HEIC / HEIF 都能读）补齐"拍摄参数"，
 * 用 JPEG 头部指纹补齐"编码"信息，最后和容器那条线按 key 合并：
 * 容器有的优先用容器的（索尼 HIF 的色度/位深/传递函数只有容器里准），
 * 容器没有的才由这里补。
 */
object PhotoMeta {

    /** 一行 "S|分组" / "K|键|值" */
    private fun kv(out: MutableList<String>, key: String, value: String?) {
        val v = value?.trim().orEmpty()
        if (v.isEmpty() || v == "0" || v == "0.0") return
        out.add("K|$key|$v")
    }

    fun build(context: Context, uri: Uri, native: Array<String>?, info: HeifInfo?): Array<String> {
        val ex = runCatching { exifOf(context, uri) }.getOrNull()
        // 容器这条线已经给出的 key：同样的东西不要再写一遍，避免详情卡出现两行
        val have = HashSet<String>()
        native?.forEach { line ->
            val p = line.split('|')
            if (p.size >= 2 && p[0] == "K") have.add(p[1])
        }

        val out = ArrayList<String>()

        // ---------------------------------------------------------------- 拍摄参数
        if (ex != null && "相机" !in have) {
            val camRows = ArrayList<String>()
            val make = ex.getAttribute(ExifInterface.TAG_MAKE)?.trim().orEmpty()
            val model = ex.getAttribute(ExifInterface.TAG_MODEL)?.trim().orEmpty()
            val camera = when {
                model.isEmpty() -> make
                make.isEmpty() -> model
                model.startsWith(make, true) -> model
                else -> "$make $model"
            }
            kv(camRows, "相机", camera)

            val lensMake = runCatching { ex.getAttribute("LensMake") }.getOrNull()?.trim().orEmpty()
            val lensModel = runCatching { ex.getAttribute("LensModel") }.getOrNull()?.trim().orEmpty()
            kv(camRows, "镜头",
                if (lensMake.isEmpty()) lensModel
                else if (lensModel.startsWith(lensMake, true)) lensModel
                else "$lensMake $lensModel")

            val dt = ex.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL)
                ?: ex.getAttribute(ExifInterface.TAG_DATETIME)
            // EXIF 是 "2026:12:03 16:13:48"，日期段换短横线才像人写的
            kv(camRows, "拍摄时间", dt?.let { d ->
                if (d.length >= 19) d.substring(0, 10).replace(':', '-') + " " + d.substring(11)
                else d.replaceFirst(':', '-')
            })

            val exp = ex.getAttributeDouble(ExifInterface.TAG_EXPOSURE_TIME, 0.0)
            if (exp > 0) {
                kv(camRows, "快门", if (exp >= 1.0) "%.1f s".format(exp)
                else "1/${(1.0 / exp).roundToInt()} s")
            }
            val fnum = ex.getAttributeDouble(ExifInterface.TAG_F_NUMBER, 0.0)
            if (fnum > 0) kv(camRows, "光圈", "f/%.1f".format(fnum))
            val iso = runCatching { ex.getAttributeInt(ExifInterface.TAG_ISO, 0) }.getOrDefault(0)
                .let { if (it > 0) it else ex.getAttributeInt(ExifInterface.TAG_ISO_SPEED_RATINGS, 0) }
            if (iso > 0) kv(camRows, "ISO", iso.toString())
            val fl = ex.getAttributeDouble(ExifInterface.TAG_FOCAL_LENGTH, 0.0)
            if (fl > 0) kv(camRows, "焦距", "%.0f mm".format(fl))
            val fl35 = ex.getAttributeInt(ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM, 0)
            if (fl35 > 0) kv(camRows, "等效焦距", "$fl35 mm")
            val ev = ex.getAttributeDouble(ExifInterface.TAG_EXPOSURE_BIAS_VALUE, 0.0)
            if (abs(ev) > 0.001) kv(camRows, "曝光补偿", "%+.1f EV".format(ev))
            kv(camRows, "曝光模式", programName(
                ex.getAttributeInt(ExifInterface.TAG_EXPOSURE_PROGRAM, 0)))
            val wb = ex.getAttributeInt(ExifInterface.TAG_WHITE_BALANCE, -1)
            kv(camRows, "白平衡", when (wb) {
                0 -> "自动"
                1 -> "手动"
                else -> null
            })

            if (camRows.isNotEmpty()) {
                out.add("S|拍摄参数")
                camRows.forEach { if (!have.contains(it.split('|')[1])) out.add(it) }
            }

            // ------------------------------------------------------------ 位置
            val gpsRows = ArrayList<String>()
            val ll = FloatArray(2)
            if (runCatching { ex.getLatLong(ll) }.getOrDefault(false)) {
                kv(gpsRows, "纬度", "%.6f°".format(ll[0]))
                kv(gpsRows, "经度", "%.6f°".format(ll[1]))
            }
            val alt = ex.getAttributeDouble(ExifInterface.TAG_GPS_ALTITUDE, Double.NaN)
            if (!alt.isNaN()) {
                val ref = ex.getAttributeInt(ExifInterface.TAG_GPS_ALTITUDE_REF, 0)
                val v = if (ref == 1) -alt else alt
                kv(gpsRows, "海拔", "%.0f m".format(v))
            }
            if (gpsRows.isNotEmpty()) {
                out.add("S|位置")
                out.addAll(gpsRows)
            }
        }

        // ---------------------------------------------------------------- 容器那条线
        if (native != null) out.addAll(native)

        // ---------------------------------------------------------------- 文件与编码
        val fmt = formatOf(context, uri)
        val head = if (fmt == "JPEG") JpegImage.head(context, uri) else null
        val w = info?.width ?: head?.width
            ?: ex?.getAttributeInt(ExifInterface.TAG_PIXEL_X_DIMENSION, 0)?.takeIf { it > 0 }
        val h = info?.height ?: head?.height
            ?: ex?.getAttributeInt(ExifInterface.TAG_PIXEL_Y_DIMENSION, 0)?.takeIf { it > 0 }

        val enc = ArrayList<String>()
        if (w != null && h != null) {
            kv(enc, "分辨率", "$w × $h（%.1f MP）".format(w.toDouble() * h / 1e6))
        }
        kv(enc, "文件大小", sizeText(context, uri))
        kv(enc, "格式", when (fmt) {
            "HEIC" -> "HEIC（HEVC 编码的图片）"
            "HEIF" -> "HEIF"
            "JPEG" -> buildString {
                append("JPEG")
                val c = info?.chroma ?: head?.chroma
                val b = info?.bitDepth ?: head?.bitDepth
                if (c != null) append(" · $c")
                if (b != null) append(" · ${b}bit")
                val g = head?.gainMap == true
                if (g) append(" · Ultra HDR 增益图")
            }
            else -> fmt
        })
        if (info != null) {
            kv(enc, "色彩原色", info.colorSpace)
            kv(enc, "传递函数", info.transfer)
        } else if (head != null) {
            kv(enc, "色彩原色", head.color)
            kv(enc, "传递函数", if (head.gainMap) "Ultra HDR（含增益图）" else "sRGB")
        }
        if (fmt != "JPEG") {
            // JPEG 的色度/位深已经写在"格式"那一行，HEIC 由容器那行给，这里只补空缺
            kv(enc, "色度抽样", info?.chroma)
            kv(enc, "位深", info?.bitDepth?.let { "$it bit" })
        }
        kv(enc, "满量程", info?.fullRange?.let { if (it) "全范围（0 为黑）" else "有限范围（16-235）" })
        val kept = enc.filter { !have.contains(it.split('|')[1]) }
        if (kept.isNotEmpty()) {
            out.add("S|文件与编码")
            out.addAll(kept)
        }
        return out.toTypedArray()
    }

    // ---------------------------------------------------------------- 工具

    private fun exifOf(context: Context, uri: Uri): ExifInterface? {
        if (uri.scheme == "file") {
            val p = uri.path ?: return null
            return ExifInterface(p)
        }
        val pfd = context.contentResolver.openFileDescriptor(uri, "r") ?: return null
        return pfd.use { ExifInterface(it.fileDescriptor) }
    }

    private fun formatOf(context: Context, uri: Uri): String {
        var n = (uri.lastPathSegment ?: "").lowercase()
        // 文件管理器给的 content://media/.../123 没有扩展名，按显示名再认一次
        if (n.none { it == '.' } && uri.scheme == "content") {
            val display = runCatching {
                context.contentResolver.query(
                    uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null
                )?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
            }.getOrNull()
            if (!display.isNullOrBlank()) n = display.lowercase()
        }
        return when {
            n.endsWith(".heic") -> "HEIC"
            n.endsWith(".heif") || n.endsWith(".hif") -> "HEIF"
            n.endsWith(".jpg") || n.endsWith(".jpeg") -> "JPEG"
            n.endsWith(".png") -> "PNG"
            n.endsWith(".mp4") || n.endsWith(".mov") -> "视频"
            else -> "未知"
        }
    }

    private fun sizeText(context: Context, uri: Uri): String? = runCatching {
        val bytes = if (uri.scheme == "file") {
            uri.path?.let { File(it).length() } ?: 0L
        } else {
            context.contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize } ?: 0L
        }
        if (bytes <= 0L) null
        else if (bytes >= 1 shl 20) "%.1f MB".format(bytes / 1048576.0)
        else "%.0f KB".format(bytes / 1024.0)
    }.getOrNull()

    private fun programName(v: Int): String? = when (v) {
        1 -> "手动"
        2 -> "程序自动"
        3 -> "光圈优先"
        4 -> "快门优先"
        5 -> "创意程序"
        6 -> "运动"
        7 -> "人像"
        8 -> "风景"
        else -> null
    }
}
