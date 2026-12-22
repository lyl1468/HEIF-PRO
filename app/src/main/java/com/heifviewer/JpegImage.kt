package com.heifviewer

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.BitmapRegionDecoder
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.Paint
import android.graphics.ColorSpace
import android.graphics.Gainmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ShortBuffer
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * JPEG 这一侧的解码入口（普通 JPEG + Ultra HDR）。
 *
 * 为什么单独一个文件：HEIF 走的是 native 那套（libheif + 自己的 HLG 色调映射），
 * 这条线一行都不碰，避免把已经调好的 HDR 显示弄坏。JPEG 全部用平台的
 * ImageDecoder，成品统一到源色域（sRGB 用 Named.SRGB），亮度约定与 HEIC 一致：
 *
 *   F16 / LINEAR_EXTENDED_SRGB，1.0 = 203nit 参考白，HDR 峰值 = 屏幕余量。
 *
 * Ultra HDR（ISO 21496-1，DJI 那种"jpg 带 HDR 效果"）的查看器主路径：
 *   · Android 14+ 且屏幕 HDR 真开出来（!sdrTonemap）：整图/预览/1:1 补丁都只出
 *     8bit 平台底图 + `Bitmap.gainmap`，由 HWUI 的增益图着色器（SkGainmapShader）
 *     在 GPU 实时合成；HDR/SDR 切换走成对缓存换底图，不重跑 CPU 合成。
 *     native 只负责降采样+锐化（整图）与补丁裁切/旋转，不再写 RGBA_F16。
 *   · Android<14 或屏幕没有 HDR 余量：保留 CPU 逐像素合成（ToneCurve / 软肩 /
 *     RGBA_F16 或 8bit 滚降）作为回退；滤镜锚定（filterAnchor）与另存也固定走 CPU。
 * 1:1 局部补丁从原增益图裁出对应小块，用 `Gainmap(原Gainmap, 裁块)` 挂到补丁上。
 */
object JpegImage {

    fun isJpegName(name: String?): Boolean {
        val n = name?.lowercase() ?: return false
        return n.endsWith(".jpg") || n.endsWith(".jpeg")
    }

    /** 名字拿不到时（SAF 的 content:// 可能没有扩展名）就看头三个字节 */
    fun isJpeg(context: Context, uri: Uri): Boolean {
        if (isJpegName(uri.lastPathSegment)) return true
        if (isJpegName(displayName(context, uri))) return true
        return runCatching {
            context.contentResolver.openInputStream(uri)?.use { s ->
                val b = ByteArray(3)
                s.read(b) == 3 && b[0] == 0xFF.toByte() &&
                    b[1] == 0xD8.toByte() && b[2] == 0xFF.toByte()
            } ?: false
        }.getOrDefault(false)
    }

    private fun displayName(context: Context, uri: Uri): String? {
        if (uri.scheme == "file") return uri.lastPathSegment
        return runCatching {
            context.contentResolver.query(
                uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null
            )?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        }.getOrNull()
    }

    // ------------------------------------------------------------ 头部指纹

    /**
     * 详情卡要的"编码侧事实"，JPEG 全写在文件头里：分辨率、色度抽样、位深、
     * 色彩（ICC 描述串）、有没有 Ultra HDR 增益图。读 512KB 就够，比整图解码便宜两个数量级。
     *
     * 以前 `infoFor` 把这些硬编码成"4:2:0 / Display P3 / sRGB"，所以除索尼 HIF 之外
     * 详情卡上的编码信息全是错的。
     */
    class Head(
        val width: Int,
        val height: Int,
        val chroma: String,
        val bitDepth: Int,
        val color: String,
        val gainMap: Boolean
    )

    private val headCache = HashMap<String, Head>()

    fun head(context: Context, uri: Uri): Head? {
        val key = uri.toString()
        synchronized(headCache) { headCache[key]?.let { return it } }
        val h = runCatching { scanHead(context, uri) }.getOrNull() ?: return null
        synchronized(headCache) {
            if (headCache.size > 12) headCache.clear()
            headCache[key] = h
        }
        return h
    }

    private fun scanHead(context: Context, uri: Uri): Head? {
        val t0 = System.currentTimeMillis()
        val buf = ByteArray(512 * 1024)
        var n = 0
        context.contentResolver.openInputStream(uri)?.use { st ->
            while (n < buf.size) {
                val r = st.read(buf, n, buf.size - n)
                if (r <= 0) break
                n += r
            }
        }
        val tRead = System.currentTimeMillis()
        if (n < 4) return null
        if (buf[0] != 0xFF.toByte() || buf[1] != 0xD8.toByte()) return null

        var w = 0
        var hgt = 0
        var bit = 8
        var chroma = "4:2:0"
        var found = false
        var i = 2
        val appSpans = ArrayList<IntArray>(8)
        var appBytes = 0
        while (i < n - 4 && !found) {
            if (buf[i] != 0xFF.toByte()) { i++; continue }
            val m = buf[i + 1].toInt() and 0xFF
            if (m == 0xD8 || m == 0x01 || (m in 0xD0..0xD7)) { i += 2; continue }
            if (m == 0xD9 || m == 0xDA) break
            val len = ((buf[i + 2].toInt() and 0xFF) shl 8) or (buf[i + 3].toInt() and 0xFF)
            if (len < 2 || i + 2 + len > n) break
            if (m in 0xE0..0xEF && len > 4) {
                appSpans.add(intArrayOf(i + 4, i + 2 + len))
                appBytes += len - 2
            }
            val sof = m in 0xC0..0xC3 || m in 0xC5..0xC7 || m in 0xC9..0xCB || m in 0xCD..0xCF
            if (sof) {
                bit = buf[i + 4].toInt() and 0xFF
                hgt = ((buf[i + 5].toInt() and 0xFF) shl 8) or (buf[i + 6].toInt() and 0xFF)
                w = ((buf[i + 7].toInt() and 0xFF) shl 8) or (buf[i + 8].toInt() and 0xFF)
                val nf = buf[i + 9].toInt() and 0xFF
                if (nf >= 3 && i + 10 + 3 * nf <= n) {
                    val yHv = buf[i + 11].toInt() and 0xFF
                    val cHv = buf[i + 14].toInt() and 0xFF
                    val yH = yHv shr 4
                    val yV = yHv and 0x0F
                    val cH = cHv shr 4
                    val cV = cHv and 0x0F
                    chroma = when {
                        cH == yH && cV == yV -> "4:4:4"
                        cH * 2 == yH && cV == yV -> "4:2:2"
                        cH * 2 == yH && cV * 2 == yV -> "4:2:0"
                        cH * 4 == yH && cV == yV -> "4:1:1"
                        cH == 0 && cV == 0 -> "未知"
                        else -> "$yH:$cH"
                    }
                }
                found = true
            }
            i += 2 + len
        }
        if (w <= 0 || hgt <= 0) return null

        // 只在 APP 段（EXIF/XMP/gainmap）载荷里搜文本；以前扫整段 512KB × 7 个关键词要 300~650ms
        val tParse = System.currentTimeMillis()
        val mask = hitMask(buf, appSpans)
        val color = when {
            mask and 0b11 != 0 -> "Display P3"
            mask and 0b1100 != 0 -> "Adobe RGB"
            mask and 0b110000 != 0 -> "BT.2020"
            mask and (1 shl 6) != 0 -> "ICC（自定义）"
            else -> "sRGB"
        }
        val gain = mask and (0b111 shl 7) != 0
        android.util.Log.d("JpegPhase", "scanHead n=$n read=${tRead - t0} parse=${tParse - tRead} text=${System.currentTimeMillis() - tParse} appBytes=$appBytes gain=$gain mask=$mask")
        return Head(w, hgt, chroma, bit, color, gain)
    }

    private val headNeedles = arrayOf(
        "Display P3", "DisplayP3", "Adobe RGB", "AdobeRGB", "BT.2020", "Rec. 2020",
        "ICC_PROFILE", "hdrgm", "iso:ts:21496", "hdr-gain-map"
    )
    private val headNeedleBytes = Array(headNeedles.size) { headNeedles[it].toByteArray(Charsets.US_ASCII) }
    private val headNeedleByFirst = Array<IntArray?>(256) { c ->
        val idx = headNeedles.indices.filter { headNeedleBytes[it][0].toInt() == c }.toIntArray()
        if (idx.isEmpty()) null else idx
    }

    /** 单遍扫描 APP 段载荷，用首字节查表只比对该比的关键词，一次拿到颜色空间/增益图标记 */
    private fun hitMask(buf: ByteArray, spans: List<IntArray>): Int {
        var mask = 0
        val all = (1 shl headNeedles.size) - 1
        for (sp in spans) {
            val s = sp[0]
            val e = sp[1]
            var i = s
            while (i < e && mask != all) {
                val cand = headNeedleByFirst[buf[i].toInt() and 0xFF] ?: run { i++; null } ?: continue
                for (k in cand) {
                    if (mask and (1 shl k) != 0) continue
                    val b = headNeedleBytes[k]
                    if (i + b.size <= e && buf[i] == b[0]) {
                        var j = 1
                        while (j < b.size && buf[i + j] == b[j]) j++
                        if (j == b.size) mask = mask or (1 shl k)
                    }
                }
                i++
            }
        }
        return mask
    }

    private fun ascii(buf: ByteArray, n: Int, needle: String): Boolean {
        val b = needle.toByteArray(Charsets.US_ASCII)
        var i = 0
        while (i <= n - b.size) {
            if (buf[i] == b[0]) {
                var k = 1
                while (k < b.size && buf[i + k] == b[k]) k++
                if (k == b.size) return true
            }
            i++
        }
        return false
    }

    // ------------------------------------------------------------ 尺寸 / 宽高比

    /**
     * 正立尺寸。JPEG 的宽高都写在 SOF 里，但竖拍靠 EXIF Orientation 转，
     * 所以这里要把 5/6/7/8 这四种"转 90°"的换过来。
     */
    private val boundsCache = HashMap<String, IntArray>()
    private val orientCache = HashMap<String, Int>()

    fun bounds(context: Context, uri: Uri): IntArray? {
        val key = uri.toString()
        synchronized(boundsCache) { boundsCache[key]?.let { return it } }
        val r = runCatching {
            val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            // 只填 o 不解图：decodeFileDescriptor 在这种模式下本来就返回 null，
            // 不能拿它的返回值当"打开成功"的判断
            val pfd = HeifLoader.openFd(context, uri) ?: return@runCatching null
            pfd.use { f -> BitmapFactory.decodeFileDescriptor(f.fileDescriptor, null, o) }
            val w = o.outWidth
            val h = o.outHeight
            if (w <= 0 || h <= 0) return@runCatching null
            val rot = runCatching { orientationOf(context, uri) }.getOrDefault(1)
            val swap = rot == 5 || rot == 6 || rot == 7 || rot == 8
            if (swap) intArrayOf(h, w) else intArrayOf(w, h)
        }.getOrNull()
        if (r != null) synchronized(boundsCache) {
            if (boundsCache.size > 24) boundsCache.clear()
            boundsCache[key] = r
        }
        return r
    }

    /** EXIF Orientation，读不到给 1（不转） */
    fun orientationOf(context: Context, uri: Uri): Int {
        val key = uri.toString()
        synchronized(orientCache) { orientCache[key]?.let { return it } }
        val o = runCatching {
            context.contentResolver.openInputStream(uri)?.use { s -> orientationOf(s) } ?: 1
        }.getOrDefault(1)
        synchronized(orientCache) {
            if (orientCache.size > 24) orientCache.clear()
            orientCache[key] = o
        }
        return o
    }

    private fun orientationOf(s: InputStream): Int {
        // APP1 里那张 TIFF 头：只找 0x0112 这一个 tag，别为它背一整个 ExifInterface
        val head = ByteArray(64 * 1024)
        val n = runCatching { s.read(head) }.getOrDefault(-1)
        if (n < 32) return 1
        if (head[0] != 0xFF.toByte() || head[1] != 0xD8.toByte()) return 1
        var i = 2
        while (i < n - 4) {
            if (head[i] != 0xFF.toByte()) return 1
            val marker = head[i + 1].toInt() and 0xFF
            if (marker == 0xDA || marker == 0xD9) return 1
            val len = ((head[i + 2].toInt() and 0xFF) shl 8) or (head[i + 3].toInt() and 0xFF)
            if (len < 2 || i + 2 + len > n) return 1
            if (marker == 0xE1 && head[i + 4] == 'E'.code.toByte() &&
                head[i + 5] == 'x'.code.toByte()
            ) {
                val tiff = i + 10
                val le = head[tiff] == 'I'.code.toByte()
                fun u16(p: Int): Int = if (le) {
                    (head[p].toInt() and 0xFF) or ((head[p + 1].toInt() and 0xFF) shl 8)
                } else {
                    ((head[p].toInt() and 0xFF) shl 8) or (head[p + 1].toInt() and 0xFF)
                }
                fun u32(p: Int): Int = if (le) {
                    u16(p) or (u16(p + 2) shl 16)
                } else {
                    (u16(p) shl 16) or u16(p + 2)
                }
                val ifd0 = tiff + u32(tiff + 4)
                if (ifd0 + 2 > n) return 1
                val cnt = u16(ifd0)
                for (k in 0 until cnt) {
                    val p = ifd0 + 2 + k * 12
                    if (p + 12 > n) return 1
                    if (u16(p) == 0x0112) return u16(p + 8).coerceIn(1, 8)
                }
            }
            i += 2 + len
        }
        return 1
    }

    // ------------------------------------------------------------ 解码

    /**
     * 源图色彩空间。
     *
     * [BitmapRegionDecoder] 不认 ICC，解出来的块一律被标成 sRGB —— 而大疆给的是 Display P3。
     * 1:1 补丁要跟底图同一个色域，就得知道源图是 P3 还是 sRGB：这里用一次 96px 的小解拿标，
     * 结果按 uri 缓存进 [Src]，每张图只付一次钱。
     */
    private val csCache = HashMap<String, ColorSpace>()

    fun colorSpaceOf(context: Context, uri: Uri): ColorSpace? {
        val key = uri.toString()
        synchronized(csCache) { csCache[key] }?.let { return it }
        val cs = runCatching {
            val b = decodeBitmap(context, uri, 96, sharpenIt = false, overSample = false) ?: return@runCatching null
            val c = b.colorSpace
            b.recycle()
            c
        }.getOrNull()
        if (cs != null) synchronized(csCache) { csCache[key] = cs }
        return cs
    }

    private fun targetSize(w: Int, h: Int, maxDim: Int): Pair<Int, Int> {
        val longest = max(w, h)
        if (maxDim <= 0 || longest <= maxDim) return w to h
        val k = maxDim.toFloat() / longest
        return max(1, (w * k).roundToInt()) to max(1, (h * k).roundToInt())
    }

    private fun decodeBitmap(context: Context, uri: Uri, maxDim: Int,
                             sharpenIt: Boolean = true,
                             overSample: Boolean = true): Bitmap? = runCatching {
        val t0 = System.currentTimeMillis()
        val src = ImageDecoder.createSource(context.contentResolver, uri)
        var srcW = 0
        var srcH = 0
        val big = ImageDecoder.decodeBitmap(src) { decoder, info, _ ->
            val (w, h) = targetSize(info.size.width, info.size.height, maxDim)
            srcW = w
            srcH = h
            // 先按源色彩空间解，不用平台默认的 sRGB：带 P3 ICC 的图一旦折进 sRGB，
            // 广色域当场被裁掉，之后再转也补不回来。输出位图按源色域打标，交系统映射面板。
            // 统一用 ColorSpace.Named.SRGB（而不是 ICC 解析出来的那个 profile 对象）：
            // 两者数值上是同一条曲线，但 Skia 会比"对象不同"并做一次转换，8bit 上这一步
            // 会把底图整体压暗几级 —— 而 BRD 出来的补丁挂的是 Named.SRGB，两块颜色就对不上，
            // 放大时补丁边界会显出一条亮度缝。
            runCatching {
                val cs = info.colorSpace
                decoder.setTargetColorSpace(
                    if (cs != null && cs.model == ColorSpace.Model.RGB && !cs.isSrgb) cs
                    else ColorSpace.get(ColorSpace.Named.SRGB)
                )
            }
            // 目标尺寸之上再多解一档（长边 ×1.6），最后这一步缩放交给我们自己的面积平均。
            // 平台那步是"幂次抽样 + 双线性"，0.6 左右的零头只剩两个抽头，高频就在那里被抹平，
            // 之后只能靠锐化拿白边换锐度。多解一档再面积平均，等于把低通滤波补完整。
            val big1 = if (overSample) (maxDim * 1.6f).toInt() else maxDim
            val (dw, dh) = targetSize(info.size.width, info.size.height, big1)
            runCatching { decoder.setTargetSize(dw, dh) }
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            decoder.isMutableRequired = true
        }
        // 平台把增益图挂在解码结果上，**只有这一张有**：缩放后的新位图是另建的，
        // 系统不会自动带过去。先把它抓在手里，缩完再接回成品 ——
        // 少了这一步，整图就是纯 SDR，HDR 药丸点了也没有任何变化。
        val tDec = System.currentTimeMillis()
        val gmKeep = gainmapOf(big)
        val bmp = if (big.width != srcW && big.height != srcH) {
            val small = resample(big, srcW, srcH)
            if (small !== big) big.recycle()
            small
        } else big
        val tRes = System.currentTimeMillis()
        if (bmp !== big && gmKeep != null) carryGainmap(gmKeep, bmp)
        if (sharpenIt) sharpen(bmp, SHARPEN_A)
        android.util.Log.d("JpegPhase", "decodeBitmap maxDim=$maxDim platform=${tDec - t0}ms resample=${tRes - tDec}ms sharpen=${System.currentTimeMillis() - tRes}ms")
        // JPEG 没有透明通道，但 ImageDecoder 仍会给出 32 位带 alpha 的位图，
        // 并把 hasAlpha/premultiplied 置 true。于是整张底图在 GPU 上走
        // "预乘 alpha 混合"路径：RGB 被 alpha 再乘一次，画面整体暗 9%，
        // 而补丁（BitmapRegionDecoder 给的是不透明位图）走 opaque 直通 ——
        // 两块拼在一起，边界就是一道 30 级的亮度台阶。
        // 关掉 alpha 标记，让它走 opaque 快路径，颜色才和补丁对得上。
        runCatching { bmp.setHasAlpha(false) }
        // 底图和补丁必须用**同一个** ColorSpace 对象上屏。
        // ImageDecoder 给的是 ICC profile（曲线与标准 sRGB 有细微差别），
        // 补丁走的是标准 sRGB：两者混着画，同一处像素在屏幕上差 7% 亮度，
        // 放大后补丁边界就是一块"更亮的矩形"。统一到平台标准 sRGB。
        bmp.colorSpace?.let { cs ->
            if (cs.isSrgb) runCatching { bmp.setColorSpace(ColorSpace.get(ColorSpace.Named.SRGB)) }
            // 全图/预览解出来顺手记下源色域：补丁那边 [colorSpaceOf] 就不用再解一次 96px 了
            // （实测那次小解要 180~270ms，每换一张图都要付一次）
            bmp.colorSpace?.let { synchronized(csCache) { csCache[uri.toString()] = it } }
        }

        android.util.Log.d("JpegPhase", "dec ${big.width}x${big.height} -> ${bmp.width}x${bmp.height} " +
            "cs=${bmp.colorSpace?.name} ${bmp.config} gm=${gmKeep != null}")
        bmp
    }.getOrNull()

    /**
     * 把增益图接到一张新位图上。
     *
     * [Gainmap] 是"元数据壳 + 一张增益图位图"，壳本身不绑底图，所以可以直接沿用；
     * 但为了不让它跟着被回收掉的那张底图共用生命周期，这里复制一份壳。
     */
    private fun carryGainmap(from: Gainmap, to: Bitmap): Boolean {
        if (Build.VERSION.SDK_INT < 34) return false
        return runCatching { to.setGainmap(Gainmap(from, from.gainmapContents)) }.isSuccess
    }

    /** 缩图补偿锐化力度 */
    private val SHARPEN_A = 0.08f

    /**
     * 五点拉普拉斯锐化，`a` 越大越狠。[SHARPEN_A] 只补回缩图丢的那部分。
     * 只在底图/预览这种"从大图缩小"的位图上用，1:1 补丁是原生采样，不需要也不能锐。
     */
    private fun sharpen(bmp: Bitmap, a: Float = SHARPEN_A): Bitmap {
        if (bmp.config != Bitmap.Config.ARGB_8888) return bmp
        val w = bmp.width
        val h = bmp.height
        if (w < 8 || h < 8) return bmp
        val px = IntArray(w * h)
        runCatching { bmp.getPixels(px, 0, w, 0, 0, w, h) }.onFailure { return bmp }
        val out = IntArray(w * h)
        for (y in 0 until h) {
            val row = y * w
            val up = if (y > 0) row - w else row
            val dn = if (y < h - 1) row + w else row
            for (x in 0 until w) {
                val i = row + x
                val c = px[i]
                val l = px[if (x > 0) i - 1 else i]
                val r = px[if (x < w - 1) i + 1 else i]
                val u = px[up + x]
                val d = px[dn + x]
                var nr = 0; var ng = 0; var nb = 0
                var sh = 0
                for (k in 0 until 3) {
                    sh = k * 8
                    val cv = (c shr sh) and 0xFF
                    val sum = ((l shr sh) and 0xFF) + ((r shr sh) and 0xFF) +
                            ((u shr sh) and 0xFF) + ((d shr sh) and 0xFF)
                    val v = cv + a * (4 * cv - sum)
                    val iv = v.toInt().coerceIn(0, 255)
                    // 位序是 ARGB：k=0 是蓝、1 是绿、2 是红，别按书写顺序当成 RGB（换错就是整张变色）
                    when (k) {
                        0 -> nb = iv
                        1 -> ng = iv
                        else -> nr = iv
                    }
                }
                out[i] = (c and 0xFF000000.toInt()) or (nr shl 16) or (ng shl 8) or nb
            }
        }
        runCatching { bmp.setPixels(out, 0, w, 0, 0, w, h) }
        return bmp
    }

    /**
     * 注意 [w]/[h] 必须是**原图正立尺寸**，不是这次解码出来的位图尺寸。
     * 查看器靠它判断"底图还不够清晰、该补 1:1 补丁"，给成解码尺寸就永远不补。
     */
    private fun infoFor(w: Int, h: Int, head: Head?, gainMap: Boolean): HeifInfo = HeifInfo(
        width = w, height = h,
        chroma = head?.chroma ?: "4:2:0",
        bitDepth = head?.bitDepth ?: 8,
        colorSpace = head?.color ?: "sRGB",
        transfer = if (gainMap) "Ultra HDR" else "SDR",
        fullRange = true,
        hasGainMap = gainMap
    )

    /**
     * 同一张图的预览正在解时，全图解码先等它落地（最多 1.5s）。
     * 两条都是重活，挤在一起跑实测各自慢一倍（预览 400→940ms、全图 600→1200ms）；
     * 排个队：预览 ~400ms 先出画（已经是 HDR），全图等它完了再独占 CPU。
     */
    private class MainDecode(val bmp: Bitmap, val gm: Gainmap?, val composed: Boolean)

    /**
     * 全图解码的原生融合快路径：平台解出 1.6× 过采样底图后，一次 native 调用完成
     * 降采样 + 锐化 +（HDR 档）增益图合成，直接写出最终位图 —— 不再落 8bit 中间位图、
     * 不再 getPixels/setPixels 三遍拷贝。返回 null 时由调用方走原 Kotlin 管线。
     */
    private fun decodeMain(context: Context, uri: Uri, maxDim: Int, hdr: Boolean,
                           peak: Float): MainDecode? {
        if (!JpegNative.available) return null
        return runCatching {
            val t0 = System.currentTimeMillis()
            val src = ImageDecoder.createSource(context.contentResolver, uri)
            var srcW = 0
            var srcH = 0
            val big = ImageDecoder.decodeBitmap(src) { decoder, info, _ ->
                val (w, h) = targetSize(info.size.width, info.size.height, maxDim)
                srcW = w
                srcH = h
                runCatching {
                    val cs = info.colorSpace
                    decoder.setTargetColorSpace(
                        if (cs != null && cs.model == ColorSpace.Model.RGB && !cs.isSrgb) cs
                        else ColorSpace.get(ColorSpace.Named.SRGB)
                    )
                }
                val big1 = (maxDim * 1.6f).toInt()
                val (dw, dh) = targetSize(info.size.width, info.size.height, big1)
                runCatching { decoder.setTargetSize(dw, dh) }
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                decoder.isMutableRequired = true
            }
            val tDec = System.currentTimeMillis()
            val gm = gainmapOf(big)
            val cs = big.colorSpace
            val csNorm = if (cs != null && cs.isSrgb) ColorSpace.get(ColorSpace.Named.SRGB) else cs
            val useGain = hdr && gm != null
            // Android 14+ 且屏幕真能出 HDR：HDR 档不再 CPU 合成 RGBA_F16，
            // 只让 native 做降采样+锐化出 8bit 底图，再把平台 Gainmap 挂回去交给 HWUI 实时合成。
            // 这样整图/预览/1:1 补丁与 Apple HEIC 同一套 Gainmap 路径，内存也少一半。
            if (useGain && gpuGainmapHdr()) {
                val g = gm!!
                val dstGpu = Bitmap.createBitmap(
                    srcW, srcH, Bitmap.Config.ARGB_8888, true,
                    csNorm ?: ColorSpace.get(ColorSpace.Named.SRGB)
                )
                val okGpu = JpegNative.process(
                    big, dstGpu, srcW, srcH, SHARPEN_A,
                    0, null, null, 0, 0, 0, 0,
                    null, null, null, null, null, null, null, 0, 0f, 0f, 0f, false,
                    0f, 0f, 0f, 0f, nThreads()
                )
                val attached = okGpu && attachGainmapTo(dstGpu, g, g.gainmapContents)
                if (attached) {
                    val tGpu = System.currentTimeMillis()
                    big.recycle()
                    runCatching { dstGpu.setHasAlpha(false) }
                    csNorm?.let { synchronized(csCache) { csCache[uri.toString()] = it } }
                    android.util.Log.d("JpegPhase", "decodeMain platform=${tDec - t0}ms native=${tGpu - tDec}ms -> ${srcW}x${srcH} gain=gpu gm=${g.gainmapContents.width}x${g.gainmapContents.height}")
                    return@runCatching MainDecode(dstGpu, gm, true)
                }
                dstGpu.recycle()
                android.util.Log.d("JpegPhase", "decodeMain gpu gainmap attach failed, fallback cpu")
            }
            val f16 = useGain && !sdrTonemap
            val dst = Bitmap.createBitmap(
                srcW, srcH,
                if (f16) Bitmap.Config.RGBA_F16 else Bitmap.Config.ARGB_8888,
                true,
                if (f16) ColorSpace.get(ColorSpace.Named.LINEAR_EXTENDED_SRGB)
                else (csNorm ?: ColorSpace.get(ColorSpace.Named.SRGB))
            )
            val ok = if (useGain) {
                val g = gm!!
                val full = runCatching { g.displayRatioForFullHdr }.getOrDefault(1f)
                val minR = runCatching { g.minDisplayRatioForHdrTransition }.getOrDefault(1f)
                val wgt = if (sdrTonemap) 1f else headroomWeight(peak, full, minR)
                renderGain(big, dst, srcW, srcH, g.gainmapContents,
                    g.ratioMin, g.ratioMax, g.gamma, g.epsilonSdr, g.epsilonHdr,
                    wgt, peak, SHARPEN_A, 0f, 0f, 0f, 0f)
            } else {
                JpegNative.process(
                    big, dst, srcW, srcH, SHARPEN_A,
                    0, null, null, 0, 0, 0, 0,
                    null, null, null, null, null, null, null, 0, 0f, 0f, 0f, false,
                    0f, 0f, 0f, 0f, nThreads()
                )
            }
            val tNat = System.currentTimeMillis()
            if (!ok) {
                dst.recycle()
                big.recycle()
                return@runCatching null
            }
            big.recycle()
            if (!useGain) runCatching { dst.setHasAlpha(false) }
            csNorm?.let { synchronized(csCache) { csCache[uri.toString()] = it } }
            android.util.Log.d("JpegPhase", "decodeMain platform=${tDec - t0}ms native=${tNat - tDec}ms -> ${srcW}x${srcH} gain=$useGain f16=$f16")
            MainDecode(dst, gm, useGain)
        }.getOrNull()
    }

    fun decode(context: Context, uri: Uri, maxDim: Int, hdr: Boolean, peak: Float): Decoded {
        val start = System.currentTimeMillis()
        if (hdr) syncDisplayHdr(context)
        // 融合快路径：native 一趟做完 降采样 + 锐化 +（HDR）合成
        val fast = runCatching { decodeMain(context, uri, maxDim, hdr, peak) }.getOrNull()
        if (fast != null) {
            val gmF = fast.gm
            if (fast.composed && gmF != null) runCatching { cacheGainmapFrom(context, uri, gmF) }
            val orig = bounds(context, uri)
            val info = infoFor(
                orig?.getOrNull(0) ?: fast.bmp.width,
                orig?.getOrNull(1) ?: fast.bmp.height,
                head(context, uri),
                gmF != null
            )
            android.util.Log.d("JpegPhase", "decode fast total=${System.currentTimeMillis() - start}ms composed=${fast.composed} ${fast.bmp.width}x${fast.bmp.height}")
            return Decoded(info, fast.bmp, System.currentTimeMillis() - start, hdr = fast.composed)
        }
        // HDR 以前把底图额外压到 2048（比 SDR 的 2520 还低）：一开 HDR 药丸就整片变糊。
        // 增益图和底图是同一套坐标，没必要为省那几十 MB 牺牲底图清晰度。
        val src0 = decodeBitmap(context, uri, maxDim)
            ?: throw IllegalStateException("解码 JPEG 失败")
        val gm = gainmapOf(src0)
        val orig = bounds(context, uri)
        val info = infoFor(
            orig?.getOrNull(0) ?: src0.width,
            orig?.getOrNull(1) ?: src0.height,
            head(context, uri),
            gm != null
        )

        // HDR 的呈现：解码（base + 增益图 + 全部元数据）是平台做的，这里只决定"怎么落到屏幕上"。
        // Android 14+ 且屏幕 HDR 真开出来时，增益图直接留在 8bit 底图上交给 HWUI 实时合成
        // （与 Apple HEIC 同一条平台 Gainmap 路径，整图/预览/1:1 补丁一致）；
        // 只有 Android<14 或屏幕没有 HDR 余量时才回退 CPU compose / SDR 滚降。
        if (hdr && gm != null) {
            // 这张是真 Ultra HDR：全图解码时平台已经把增益图一起解好了（1920×1080），
            // 直接抄一份进缓存给 1:1 补丁用 —— 以前这里再解一整张主图（实测 450~600ms），
            // 和正在跑的预览/全图解码抢 CPU，是"切图后 HDR 出来得慢"的主要拖累。
            runCatching { cacheGainmapFrom(context, uri, gm) }
            if (gpuGainmapHdr()) {
                runCatching { src0.setHasAlpha(false) }
                android.util.Log.d("JpegPhase", "decode hdr gpu base=${System.currentTimeMillis() - start}ms total=${System.currentTimeMillis() - start}ms ${src0.width}x${src0.height} gm=${gm.gainmapContents.width}x${gm.gainmapContents.height}")
                return Decoded(info, src0, System.currentTimeMillis() - start, hdr = true)
            }
            val tc = System.currentTimeMillis()
            val composed = runCatching { compose(src0, gm, peak) }.getOrNull()
            android.util.Log.d("JpegPhase", "decode hdr base=${tc - start}ms compose=${System.currentTimeMillis() - tc}ms total=${System.currentTimeMillis() - start}ms ${src0.width}x${src0.height}")
            if (composed != null) {
                src0.recycle()
                return Decoded(info, composed, System.currentTimeMillis() - start, hdr = true)
            }
            // 合成失败也不能把带增益图的底图直接交出去：绘制层会再叠一次增益（双重提亮）
            runCatching { src0.setGainmap(null) }
            return Decoded(info, src0, System.currentTimeMillis() - start, hdr = true)
        }
        // SDR：把增益图摘掉。窗口那时也不是 HDR 模式，平台本来就不会上增益；
        // 显式摘掉是让"药丸切 SDR"不依赖系统的余量判断。
        if (gm != null) runCatching { src0.setGainmap(null) }
        return Decoded(info, src0, System.currentTimeMillis() - start, hdr = false)
    }

    /** Ultra HDR 增益图的满血显示倍率（Gainmap.displayRatioForFullHdr）；按需探测一次 */
    fun gainFullPeak(context: Context, uri: Uri): Float {
        gmCache.get(uri.toString())?.let { return it.displayRatioForFullHdr.coerceAtLeast(1f) }
        if (Build.VERSION.SDK_INT < 34) return 1f
        return runCatching {
            val src = ImageDecoder.createSource(context.contentResolver, uri)
            val bmp = ImageDecoder.decodeBitmap(src) { d, _, _ ->
                d.setTargetSize(32, 32)
                d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            }
            val gm = bmp.gainmap
            val f = gm?.displayRatioForFullHdr ?: 1f
            if (!bmp.isRecycled) bmp.recycle()
            f.coerceAtLeast(1f)
        }.getOrDefault(1f)
    }

    /** 预览：小尺寸解一套，HDR 模式下同样合成（不然换上全尺寸会闪一下亮度） */
    fun preview(context: Context, uri: Uri, hdr: Boolean, peak: Float): Decoded? {
        val start = System.currentTimeMillis()
        if (hdr) syncDisplayHdr(context)
        val tSync = System.currentTimeMillis()
        val hd = head(context, uri)
        val tHead = System.currentTimeMillis()
        val orig = bounds(context, uri)
        val ti = System.currentTimeMillis()
        val setupMs = System.currentTimeMillis() - start
        android.util.Log.d("JpegPhase", "preview setup sync=${tSync - start} head=${tHead - tSync} bounds=${ti - tHead}")
        var bmp: Bitmap? = null
        var how = "inner"
        if (hdr && hd?.gainMap == true) {
            // HDR 档的 Ultra HDR：内嵌预览是纯 SDR（不带增益），拿它顶上去，第一眼
            // 看到的就是"没有 HDR"，要等全图（约 600ms）才亮起来 —— 这就是"切图后
            // HDR 载入慢"的来源。这里让预览本身也带 HDR：
            //   · 增益图已缓存（看过的图）：内嵌预览 + 缓存增益图合成；
            //   · 否则：平台按预览尺寸直接解带增益图的底图再合成。
            val cachedGm = gmCache.get(uri.toString())
            if (cachedGm != null) {
                val inner = innerPreview(context, uri, 900)
                if (inner != null) {
                    if (gpuGainmapHdr()) {
                        // GPU 路径：内嵌预览只当 8bit 底图，增益图挂回 Bitmap 交 HWUI 合成
                        if (attachGainmapTo(inner, cachedGm.gm, cachedGm.gainmapContents)) {
                            runCatching { inner.setHasAlpha(false) }
                            bmp = inner
                            how = "inner+gm-gpu"
                        } else {
                            inner.recycle()
                        }
                    } else {
                        val composed = runCatching { composeGm(inner, cachedGm, peak) }.getOrNull()
                        inner.recycle()
                        if (composed != null) {
                            bmp = composed
                            how = "inner+gm"
                        }
                    }
                }
            }
            if (bmp == null) {
                bmp = decodeBitmap(context, uri, 1400, sharpenIt = false, overSample = false)
                how = "platform1400"
            }
        } else {
            // 普通图 / SDR：先看容器里有没有内嵌预览图：相机/手机直出的 JPEG 大多在
            // 文件尾挂着一张完整的小 JPEG（这张 DJI 是 1280×720、0.6MB），解它只要几十毫秒
            val inner = innerPreview(context, uri, 900)
            bmp = inner ?: decodeBitmap(context, uri, 1400, sharpenIt = false, overSample = false)
            if (inner == null) how = "platform1400"
        }
        if (bmp == null) return null
        val gm = gainmapOf(bmp)
        val info = infoFor(
            orig?.getOrNull(0) ?: bmp.width,
            orig?.getOrNull(1) ?: bmp.height,
            hd,
            gm != null || hd?.gainMap == true
        )
        if (hdr && gm != null && bmp.config != Bitmap.Config.RGBA_F16) {
            val gc = runCatching { gm.gainmapContents }.getOrNull()
            android.util.Log.d("JpegPhase", "preview gm ${gc?.width}x${gc?.height} ${gc?.config} base=${bmp.width}x${bmp.height}")
            if (gpuGainmapHdr()) {
                // 预览同样挂平台 Gainmap，与全图/1:1 补丁走同一套 GPU 合成
                android.util.Log.d("JpegPhase", "preview $how gpu base=${System.currentTimeMillis() - ti}ms total=${System.currentTimeMillis() - start}ms ${bmp.width}x${bmp.height}")
                return Decoded(info, bmp, System.currentTimeMillis() - start, true, true)
            }
            // 平台解出来的预览自带增益图，有就合成，让预览和 1:1 大图观感一致
            val tc = System.currentTimeMillis()
            val composed = runCatching { compose(bmp, gm, peak) }.getOrNull()
            if (composed != null) {
                if (composed !== bmp) bmp.recycle()
                android.util.Log.d("JpegPhase", "preview $how base=${tc - ti}ms compose=${System.currentTimeMillis() - tc}ms composed ${bmp.width}x${bmp.height} total=${System.currentTimeMillis() - start}ms")
                return Decoded(info, composed, System.currentTimeMillis() - start, true, true)
            }
            runCatching { bmp.setGainmap(null) }
            return Decoded(info, bmp, System.currentTimeMillis() - start, false, true)
        }
        if (gm != null) runCatching { bmp.setGainmap(null) }
        android.util.Log.d("JpegPhase", "preview $how base=${System.currentTimeMillis() - ti}ms hdr=${bmp.config == Bitmap.Config.RGBA_F16} total=${System.currentTimeMillis() - start}ms ${bmp.width}x${bmp.height}")
        return Decoded(info, bmp, System.currentTimeMillis() - start, bmp.config == Bitmap.Config.RGBA_F16, true)
    }

    /**
     * 取容器里那张内嵌预览图（不做增益合成，纯 SDR）。
     *
     * 做法是读文件尾 2MB、从后往前找最近的一个 SOI，把它当作一段独立 JPEG 交给
     * BitmapFactory。相机直出文件的结构是"主图 → 增益图/副图 → 预览图"，
     * 所以最后一段一般就是要找的预览；尺寸不合适（太小或就是主图）就放弃，
     * 让调用方退回解主图 —— 宁可不快，也不能拿错图。
     */
    /** 只要 SOF 里颜色分量数 < 3 就当成单色 JPEG（MPO 辅助帧、灰度图） */
    private fun isMonoJpeg(bytes: ByteArray, start: Int, end: Int): Boolean {
        var i = start + 2
        while (i < end - 4) {
            if (bytes[i] != 0xFF.toByte()) { i++; continue }
            val m = bytes[i + 1].toInt() and 0xFF
            if (m == 0xD8 || m == 0x01 || m in 0xD0..0xD7) { i += 2; continue }
            if (m == 0xD9 || m == 0xDA) return false
            val len = ((bytes[i + 2].toInt() and 0xFF) shl 8) or (bytes[i + 3].toInt() and 0xFF)
            if (len < 2 || i + 2 + len > end) return false
            val sof = m in 0xC0..0xC3 || m in 0xC5..0xC7 || m in 0xC9..0xCB || m in 0xCD..0xCF
            if (sof) {
                if (i + 9 >= end) return false
                return (bytes[i + 9].toInt() and 0xFF) < 3
            }
            i += 2 + len
        }
        return false
    }

    /**
     * 有些相机/无人机把增益图或深度图作为普通 3 分量 JPEG 挂在文件尾，
     * 三个分量数值完全一样（解出来就是黑白），单看 SOF 分量数拦不住。
     * 小尺寸抽样解码检查：全图采样点都 R≈G≈B 就当成单色辅助图跳过，
     * 宁可回退解主图，也不能把黑白辅助图当缩略图。
     */
    private fun isEffectivelyGray(bytes: ByteArray, start: Int, end: Int): Boolean {
        val b = runCatching {
            BitmapFactory.decodeByteArray(
                bytes, start, end - start,
                BitmapFactory.Options().apply {
                    inSampleSize = 8
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                }
            )
        }.getOrNull() ?: return false
        val w = b.width
        val h = b.height
        var gray = w > 0 && h > 0
        if (gray) {
            val sx = maxOf(1, w / 24)
            val sy = maxOf(1, h / 24)
            var y = 0
            while (y < h && gray) {
                var x = 0
                while (x < w) {
                    val c = b.getPixel(x, y)
                    val r = android.graphics.Color.red(c)
                    val g = android.graphics.Color.green(c)
                    val bl = android.graphics.Color.blue(c)
                    if (kotlin.math.abs(r - g) > 6 || kotlin.math.abs(g - bl) > 6) {
                        gray = false
                        break
                    }
                    x += sx
                }
                y += sy
            }
        }
        b.recycle()
        return gray
    }

    private fun innerPreview(context: Context, uri: Uri, minEdge: Int): Bitmap? = runCatching {
        val t0 = System.currentTimeMillis()
        val pfd = HeifLoader.openFd(context, uri) ?: return@runCatching null
        val len: Long
        val bytes: ByteArray
        val start: Long
        pfd.use { p ->
            len = p.statSize
            if (len <= 1024) return@runCatching null
            val cap = min(len, 2L * 1024 * 1024).toInt()
            start = len - cap
            // 直接包同一个 fd 做随机读：pfd.close() 会把它一起关掉，
            // 这里不再单独 close，免得关两次
            val ins = java.io.FileInputStream(p.fileDescriptor)
            var skipped = 0L
            while (skipped < start) {
                val s = ins.skip(start - skipped)
                if (s <= 0) break
                skipped += s
            }
            if (skipped < start) return@runCatching null
            val buf = ByteArray(cap)
            var n = 0
            while (n < cap) {
                val r = ins.read(buf, n, cap - n)
                if (r <= 0) break
                n += r
            }
            if (n < 1024) return@runCatching null
            bytes = if (n == cap) buf else buf.copyOf(n)
        }
        android.util.Log.d("JpegPhase", "inner read=${System.currentTimeMillis() - t0}ms size=${bytes.size}")
        val tScan = System.currentTimeMillis()
        // Ultra HDR JPEG 的 MPF 第二帧是增益图（也是合法 JPEG，尺寸常 ≥ 900px，
        // 且可能是带轻微色调的 RGB 而不是灰度图）。它不在主图前，而在主图之后：
        // 从文件尾倒着找 SOI 会先撞上增益图，缩略图就会整格发暗发灰。
        // 有增益图标记时先定位其字节区间，扫描时直接跳过。
        val gain = if (head(context, uri)?.gainMap == true) gainSpan(context, uri) else null
        val fileBase = len - bytes.size
        var found: Bitmap? = null
        var i = bytes.size - 3
        var tried = 0
        while (i >= 0 && found == null) {
            if (bytes[i] == 0xFF.toByte() && bytes[i + 1] == 0xD8.toByte() &&
                bytes[i + 2] == 0xFF.toByte()
            ) {
                if (gain != null) {
                    val abs = fileBase + i
                    if (abs >= gain[0] && abs < gain[0] + gain[1]) { i--; continue }
                }
                // 相机 MPO（比如索尼）主图后面挂的第二帧可能是单色图 / 深度图：
                // 它是合法 JPEG，但只有 1 个颜色分量，拿它当缩略图整格就成黑白了。
                if (isMonoJpeg(bytes, i, bytes.size)) { i--; continue }
                val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, i, bytes.size - i, opts)
                val w = opts.outWidth
                val h = opts.outHeight
                // 太小起不到预览作用；和主图一样大说明这根本是主图本身
                tried++
                if ((w >= minEdge || h >= minEdge) && !isEffectivelyGray(bytes, i, bytes.size)) {
                    val o2 = BitmapFactory.Options().apply {
                        inPreferredConfig = Bitmap.Config.ARGB_8888
                    }
                    found = BitmapFactory.decodeByteArray(bytes, i, bytes.size - i, o2)
                }
            }
            i--
        }
        val raw = found ?: return@runCatching null
        val o = orientationOf(context, uri)
        val up = if (o != 1) transform(raw, o) else raw
        if (up !== raw) raw.recycle()
        android.util.Log.d("JpegPhase", "inner preview ${up.width}x${up.height} o=$o scan=${System.currentTimeMillis() - tScan}ms tried=$tried")
        up
    }.getOrNull()

    /** 这张 JPEG 有没有增益图（有才让 HDR 药丸真的干活） */
    fun gainmapOf(bmp: Bitmap): Gainmap? {
        if (Build.VERSION.SDK_INT < 34) return null
        return runCatching {
            val g = bmp.gainmap ?: return null
            val c = g.gainmapContents
            if (c.width <= 0 || c.height <= 0) null else g
        }.getOrNull()
    }

    /** 查看器 HDR 档能不能直接把平台 Gainmap 交给 GPU 合成（Android 14+ 且屏幕 HDR 真开出来） */
    private fun gpuGainmapHdr(): Boolean = Build.VERSION.SDK_INT >= 34 && !sdrTonemap

    /**
     * 把一张增益图挂到 [base] 上：元数据沿用平台 Gainmap 壳 [shell]，内容用 [contents]。
     * 查看器整图/预览/1:1 补丁都走这条，HDR 合成交给 HWUI/Skia；滤镜/另存仍走 CPU 管线。
     */
    private fun attachGainmapTo(base: Bitmap, shell: Gainmap, contents: Bitmap): Boolean {
        if (Build.VERSION.SDK_INT < 34 || base.isRecycled || contents.isRecycled) return false
        return runCatching {
            val n = Gainmap(shell, contents)
            n.gainmapDirection = shell.gainmapDirection
            n.setRatioMin(shell.ratioMin[0], shell.ratioMin[1], shell.ratioMin[2])
            n.setRatioMax(shell.ratioMax[0], shell.ratioMax[1], shell.ratioMax[2])
            n.setGamma(shell.gamma[0], shell.gamma[1], shell.gamma[2])
            n.setEpsilonSdr(shell.epsilonSdr[0], shell.epsilonSdr[1], shell.epsilonSdr[2])
            n.setEpsilonHdr(shell.epsilonHdr[0], shell.epsilonHdr[1], shell.epsilonHdr[2])
            runCatching { n.displayRatioForFullHdr = shell.displayRatioForFullHdr }
            runCatching { n.minDisplayRatioForHdrTransition = shell.minDisplayRatioForHdrTransition }
            base.setGainmap(n)
            true
        }.getOrDefault(false)
    }

    // ------------------------------------------------------------ Ultra HDR 合成

    private const val REF_WHITE = 203.0

    /**
     * 和 native 那条 HLG 曲线同一条思路：锚住 SDR 白（1.0），只把 1.0 以上的
     * HDR 余量在 PQ 域里滚降到屏幕峰值。[srcPeak] 是内容能到的最大倍数，
     * [dstPeak] 是屏幕能给到的倍数 —— 合出来的画面结构和 SDR 那张完全一致。
     */
    private class ToneCurve(srcPeak: Double, dstPeak: Double) {
        val N = 8192
        private val n = N
        private val lut = FloatArray(n + 1)
        private val peak = max(srcPeak, 1.0001)
        val lutF: FloatArray get() = lut
        val peakF: Float get() = peak.toFloat()

        init {
            val a = 1.0
            val ea = pqEncode(a * REF_WHITE)
            val eb = pqEncode(peak * REF_WHITE)
            val ed = pqEncode(min(dstPeak, peak) * REF_WHITE)
            val span = eb - ea
            val denom = ed - ea
            var q = if (denom > 1e-9) span / denom - 1.0 else 0.0
            if (!(q > 1e-6)) q = 1e-6
            val norm = 1.0 - 1.0 / (1.0 + q)
            for (i in 0..n) {
                val y = peak * i / n
                lut[i] = if (y <= a || span <= 1e-9) y.toFloat() else {
                    val e = pqEncode(y * REF_WHITE)
                    val t = min((e - ea) / span, 1.0)
                    val e2 = ea + denom * (1.0 - 1.0 / (1.0 + q * t)) / norm
                    (pqDecode(e2) / REF_WHITE).toFloat()
                }
            }
            lut[n] = min(dstPeak, peak).toFloat()
        }

        fun map(y: Float): Float {
            // NaN / 负值：直接归零。之前 NaN 会漏下去，一路变成 Inf 写进半精度，
            // 整块补丁就是蓝一块黑一块的花屏。
            if (!(y > 0f)) return 0f
            if (y <= 1f) return y
            val pos = y * n / peak
            if (pos >= n) return lut[n]
            val i = pos.toInt()
            return (lut[i] + (lut[i + 1] - lut[i]) * (pos - i)).toFloat()
        }

        private fun pqEncode(nits: Double): Double {
            val m1 = 0.1593017578125
            val m2 = 78.84375
            val c1 = 0.8359375
            val c2 = 18.8515625
            val c3 = 18.6875
            val y = max(nits, 0.0) / 10000.0
            val p = y.pow(m1)
            return ((c1 + c2 * p) / (1.0 + c3 * p)).pow(m2)
        }

        private fun pqDecode(e: Double): Double {
            val m1 = 0.1593017578125
            val m2 = 78.84375
            val c1 = 0.8359375
            val c2 = 18.8515625
            val c3 = 18.6875
            val p = max(e, 0.0).pow(1.0 / m2)
            val num = max(p - c1, 0.0)
            val den = c2 - c3 * p
            return if (den > 1e-9) (num / den).pow(1.0 / m1) * 10000.0 else 0.0
        }
    }

    /**
     * 只保证是 ARGB_8888（composeCore 按 4 字节一格读），**不再折成 sRGB**。
     *
     * 老版本这里把 P3 折进 sRGB：颜色看着"一致"了，但广色域在解码那一刻就被裁掉，
     * 合成后的图再没有 P3 信息 —— 屏再宽也放不出来，天空和绿植会偏。
     * 现在整条链路都在原色坐标里走（P3 和 sRGB 是同一条传输函数，只差原色），
     * 输出位图按源色彩空间打标，交给系统映射面板。
     */
    private fun to8888(src: Bitmap): Bitmap {
        if (src.config == Bitmap.Config.ARGB_8888) return src
        return runCatching {
            val cs = src.colorSpace ?: ColorSpace.get(ColorSpace.Named.SRGB)
            val out = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888, true, cs)
            Canvas(out).drawBitmap(src, 0f, 0f, Paint(Paint.FILTER_BITMAP_FLAG))
            out
        }.getOrDefault(src)
    }

    /** sRGB 编码值 → 线性（1.0 = 参考白） */
    private val SRGB2LIN = FloatArray(256) { i ->
        val v = i / 255f
        if (v <= 0.04045f) v / 12.92f else ((v + 0.055f) / 1.055f).pow(2.4f)
    }

    /**
     * 亮度自适应增益权重（按 sRGB 字节索引）。
     *
     * 屏幕没有 HDR 余量时，全量增益会把 232~255 整段推到白点以上，之后不管软肩怎么设计，
     * 这些像素都只能挤在 250~255 这 6 级里 —— 白墙、天花板的高频就是这样被抹平的
     * （实测亮部局部对比掉 66%，比 SDR 糊一大截）。
     *
     * 所以"要不要放大"按原始亮度来定：0.5 线性（≈sRGB 188）以下全放，0.92（≈sRGB 246）
     * 以上一点不放，中间线性过渡。亮部于是和 SDR 逐像素一致，暗部/中间调照旧提亮。
     */
    private val LIFT_W = FloatArray(256) { i ->
        ((0.45f - SRGB2LIN[i]) / 0.25f).coerceIn(0f, 1f)
    }

    /**
     * 把 base + 增益图合成成一张 F16。
     *
     * 逐像素只有查表：gain 只取决于增益图那一个字节，所以先按 0..255 预算好 256 个倍数；
     * 亮度映射再走一条 8192 项的曲线。2176×1224 大约一百毫秒上下，放在解码线程里不挡手。
     */
    /**
     * 增益图滤镜的"SDR 锚定"场景线性值（只给滤镜预览 / 1:1 补丁 / 另存用，不动查看器显示）。
     *
     * 之前是把满血增益 H 乘一个整图均值系数 norm：增益图在亮部放 2~3 倍、暗部只放 1 倍，
     * 用均值把整体拉回 SDR 亮度时，暗部也被一起乘小 —— 实测 DJI 这张 norm≈0.51，
     * 暗部死黑 +10.9%、彩度掉到预期的 0.73。
     *
     * 现在按像素锚定 SDR 底图：
     *  · 色相 / 彩度 / 暗部细节全部来自 SDR 底图本身，亮度膝点与 SDR 滤镜路径一致；
     *  · 只有底图已经很亮（亮度 0.5..1 平滑权重）且增益图 HDR 亮度 > 1 的部分，
     *    额外加入 log2(1 + H-1) 的高光层次，权重 1.5 —— 高光更耐看，但不把中间调抬爆。
     * 输出仍是线性扩展 sRGB F16（1.0 = 参考白），后续直接 →F-Log2→LUT，不再做 norm/knee。
     */
    fun anchorGainScene(sdrIn: Bitmap, hdr: Bitmap, p3: Boolean, gainWeight: Float = 1f): Bitmap? {
        if (sdrIn.isRecycled || hdr.isRecycled) return null
        if (hdr.config != Bitmap.Config.RGBA_F16) return null
        val w = hdr.width
        val h = hdr.height
        if (w <= 0 || h <= 0) return null
        var sdr = sdrIn
        if (sdr.width != w || sdr.height != h) {
            sdr = runCatching { Bitmap.createScaledBitmap(sdrIn, w, h, true) }.getOrNull() ?: return null
        }
        try {
            val cnt = w * h
            // 不用 getPixels：Android 会把 Display P3 位图转成 sRGB 打包值，
            // 后面再按 P3 矩阵/Luma 处理会过饱和并多压高光。copyPixelsToBuffer
            // 保留位图自身色域（P3 就是 P3 编码值），与期望基准同口径。
            val sdrBuf = ByteBuffer.allocate(cnt * 4).order(java.nio.ByteOrder.nativeOrder())
            sdr.copyPixelsToBuffer(sdrBuf)
            val sp = sdrBuf.array()
            val buf = ByteBuffer.allocateDirect(cnt * 8).order(java.nio.ByteOrder.nativeOrder())
            hdr.copyPixelsToBuffer(buf)
            buf.rewind()
            val hs = buf.asShortBuffer()
            // 输出直接写回同一块 direct buffer（逐像素先读后写），省掉一份整条带 ShortArray。
            // copyPixelsFromBuffer 只认 native order，这里的 hs 正是该 buffer 的 native-order 视图。
            val cR: Float; val cG: Float; val cB: Float
            if (p3) { cR = 0.228975f; cG = 0.691739f; cB = 0.079287f }
            else { cR = 0.2126f; cG = 0.7152f; cB = 0.0722f }
            val ln2 = 0.6931472f
            var i = 0
            var o = 0
            while (i < cnt) {
                val si = i * 4
                val bi0 = sp[si].toInt() and 255
                val bi1 = sp[si + 1].toInt() and 255
                val bi2 = sp[si + 2].toInt() and 255
                // 原始场景线性只用于判断增益图高光层是否该叠（和 composeApple 的底图同口径）
                val rawLum = cR * SRGB2LIN[bi0] + cG * SRGB2LIN[bi1] + cB * SRGB2LIN[bi2]
                // 与 SDR 直通路径同一条 SDR→F-Log2 场景曲线（gamma 0.88 + 按亮度的高光肩部展开）。
                var br = com.heifviewer.ui.viewer.FujiLuts.sdrScene8(bi0)
                var bg = com.heifviewer.ui.viewer.FujiLuts.sdrScene8(bi1)
                var bb = com.heifviewer.ui.viewer.FujiLuts.sdrScene8(bi2)
                val hscale = com.heifviewer.ui.viewer.FujiLuts.sdrHiScale(br, bg, bb, p3)
                br *= hscale; bg *= hscale; bb *= hscale
                val bLum = cR * br + cG * bg + cB * bb
                val hr = h2f(hs.get(o))
                val hg = h2f(hs.get(o + 1))
                val hb = h2f(hs.get(o + 2))
                val hLum = cR * hr + cG * hg + cB * hb
                var t = bLum
                if (gainWeight > 0f && hLum > 1f && rawLum > 0.5f) {
                    val x = ((rawLum - 0.5f) / 0.5f).coerceIn(0f, 1f)
                    val wgt = x * x * (3f - 2f * x)
                    t += wgt * gainWeight * (ln(1f + (hLum - 1f)) / ln2)
                }
                val g = if (bLum > 1e-6f) t / bLum else 0f
                hs.put(o, h2s(br * g))
                hs.put(o + 1, h2s(bg * g))
                hs.put(o + 2, h2s(bb * g))
                hs.put(o + 3, ONE_HALF)
                i++
                o += 4
            }
            val target = Bitmap.createBitmap(
                w, h, Bitmap.Config.RGBA_F16, true,
                ColorSpace.get(ColorSpace.Named.LINEAR_EXTENDED_SRGB)
            )
            buf.rewind()
            target.copyPixelsFromBuffer(buf)
            return target
        } catch (_: Throwable) {
            return null
        } finally {
            if (sdr !== sdrIn && !sdr.isRecycled) sdr.recycle()
        }
    }

    /**
     * 苹果 HEIC 的增益图合成。
     *
     * 和 Ultra HDR 完全同一条管线，只差参数口径：苹果 tmap 里给的是 **log2** 的
     * min/max/capacity，这里折成线性倍数再交给 [composeCore]；W（屏幕余量权重）
     * 仍按"满血需要多少余量 vs 屏幕能给多少"算，屏幕只有 4.6 倍时不会把 5 倍增益全放出去。
     */
    fun composeApple(base: Bitmap, gain: Bitmap, p: AppleGain.Params, peak: Float,
                     gOriginX: Float = 0f, gOriginY: Float = 0f,
                     gScaleX: Float = 0f, gScaleY: Float = 0f): Bitmap? {
        val mn = 2.0.pow(p.minLog2.toDouble())
        val mx = 2.0.pow(p.maxLog2.toDouble()).coerceAtLeast(mn)
        val full = 2.0.pow(p.capMax.toDouble())
        val minR = 2.0.pow(p.capMin.toDouble())
        val wgt = headroomWeight(peak, full.toFloat(), minR.toFloat())
        val b = to8888(base)
        val out = composeCore(
            b, gain,
            floatArrayOf(mn.toFloat()), floatArrayOf(mx.toFloat()), floatArrayOf(p.gamma),
            floatArrayOf(p.epsSdr), floatArrayOf(p.epsHdr), wgt, peak,
            gOriginX, gOriginY, gScaleX, gScaleY
        )
        if (b !== base) b.recycle()
        return out
    }

    /**
     * Ultra HDR JPEG 的满血线性 F16 解码（不依赖平台 Gainmap API，Android 12 也能跑）。
     * 从主图 MPF / Container 定位副图，解出增益图 + XMP 参数，用强制 F16 合成完整 HDR。
     * 供「原图 + HDR + 三路影调」的预览/导出与滤镜线性母版使用。
     */
    fun decodeUltraHdrLinear(context: Context, uri: Uri, maxDim: Int, peak: Float): Bitmap? {
        val bytes = runCatching {
            context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
        }.getOrNull() ?: return null
        if (bytes.size < 1024) return null
        val gainRange = locateGainRange(bytes) ?: return null
        if (gainRange.first < 2 || gainRange.first + gainRange.second > bytes.size) return null
        if (bytes[gainRange.first] != 0xFF.toByte() || bytes[gainRange.first + 1] != 0xD8.toByte()) return null
        val gainBytes = bytes.copyOfRange(gainRange.first, gainRange.first + gainRange.second)
        val gainXmp = findXmp(gainBytes) ?: return null
        val gMin = attrFloat(gainXmp, "GainMapMin") ?: 0f
        val gMax = attrFloat(gainXmp, "GainMapMax") ?: 1f
        val gamma = attrFloat(gainXmp, "Gamma") ?: 1f
        val epsSdr = attrFloat(gainXmp, "OffsetSDR") ?: 0f
        val epsHdr = attrFloat(gainXmp, "OffsetHDR") ?: 0f
        val capMin = attrFloat(gainXmp, "HDRCapacityMin") ?: 0f
        val capMax = attrFloat(gainXmp, "HDRCapacityMax") ?: gMax
        val gainRaw = runCatching {
            BitmapFactory.decodeByteArray(gainBytes, 0, gainBytes.size)
        }.getOrNull() ?: return null
        val gain = runCatching {
            val o = orientationOf(context, uri)
            if (o != 1) transform(gainRaw, o).also { if (it !== gainRaw) gainRaw.recycle() } else gainRaw
        }.getOrNull() ?: run { gainRaw.recycle(); return null }
        val base = decodeBitmap(context, uri, maxDim) ?: run {
            gain.recycle(); return null
        }
        val mn = 2.0.pow(gMin.toDouble()).toFloat()
        val mx = 2.0.pow(gMax.toDouble()).toFloat().coerceAtLeast(mn)
        val full = 2.0.pow(capMax.toDouble()).toFloat().coerceAtLeast(1f)
        val minR = 2.0.pow(capMin.toDouble()).toFloat().coerceIn(1f, full)
        val wgt = headroomWeight(peak, full, minR)
        // hdrgm 的 Gamma 语义与 composeCore 一致（G^gamma 后进 ln 插值），Offset 为线性域小偏移
        val out = composeCore(
            base, gain,
            floatArrayOf(mn), floatArrayOf(mx), floatArrayOf(gamma),
            floatArrayOf(epsSdr), floatArrayOf(epsHdr), wgt, peak,
            forceF16 = true
        )
        if (!base.isRecycled) base.recycle()
        if (!gain.isRecycled) gain.recycle()
        return out
    }

    private val gainSpanCache = HashMap<String, LongArray>()

    /** Ultra HDR 增益图在文件里的绝对字节区间 [起点, 长度]；读取文件头定位，不整文件读入 */
    private fun gainSpan(context: Context, uri: Uri): LongArray? {
        val key = uri.toString()
        synchronized(gainSpanCache) {
            gainSpanCache[key]?.let { return if (it.isEmpty()) null else it }
        }
        val r = runCatching {
            val pfd = HeifLoader.openFd(context, uri) ?: return@runCatching null
            pfd.use { p ->
                val fileSize = p.statSize
                if (fileSize <= 0) return@runCatching null
                val cap = minOf(fileSize, 512L * 1024).toInt()
                val buf = ByteArray(cap)
                val ins = java.io.FileInputStream(p.fileDescriptor)
                var n = 0
                while (n < cap) {
                    val k = ins.read(buf, n, cap - n)
                    if (k <= 0) break
                    n += k
                }
                parseGainRange(buf, n, fileSize, n)?.let { longArrayOf(it.first.toLong(), it.second.toLong()) }
            }
        }.getOrNull()
        synchronized(gainSpanCache) {
            if (gainSpanCache.size > 24) gainSpanCache.clear()
            gainSpanCache[key] = r ?: LongArray(0)
        }
        return r
    }

    /**
     * 定位副图增益图 [起点, 长度]：优先 MPF 的 Gain Map 条目，否则用主图 Container Item:Length 取文件尾。
     * 部分厂商（OPPO）不写 0x50000 类型位，此时用 XMP 里声明的 GainMap 长度去匹配 MPF 条目大小。
     */
    private fun locateGainRange(d: ByteArray): Pair<Int, Int>? =
        parseGainRange(d, d.size, d.size.toLong(), minOf(d.size, 2 * 1024 * 1024))

    private fun parseGainRange(prefix: ByteArray, prefixLen: Int, fileSize: Long, scanLimit: Int): Pair<Int, Int>? {
        val limit = minOf(prefixLen, scanLimit, prefix.size)
        if (limit <= 0) return null
        val text = String(prefix, 0, limit, Charsets.ISO_8859_1)
        val m = Regex("Item:Semantic=\"GainMap\"[^>]*Item:Length=\"(\\d+)\"|Item:Length=\"(\\d+)\"[^>]*Item:Semantic=\"GainMap\"")
            .find(text)
        val xmpLen = (m?.groupValues?.get(1)?.ifEmpty { m.groupValues[2] })?.toIntOrNull()
            ?.takeIf { it > 0 && it <= fileSize }
        val mpf = indexOf(prefix, "MPF\u0000".toByteArray(Charsets.US_ASCII), limit)
        if (mpf >= 0 && mpf + 16 < limit) {
            var hit: Pair<Int, Int>? = null
            runCatching {
                val base = mpf + 4
                val le = prefix[base] == 'I'.code.toByte()
                fun u16(o: Int): Int = if (le) (prefix[o].toInt() and 0xFF) or ((prefix[o + 1].toInt() and 0xFF) shl 8)
                else ((prefix[o].toInt() and 0xFF) shl 8) or (prefix[o + 1].toInt() and 0xFF)
                fun u32(o: Int): Int = if (le) (prefix[o].toInt() and 0xFF) or ((prefix[o + 1].toInt() and 0xFF) shl 8) or
                    ((prefix[o + 2].toInt() and 0xFF) shl 16) or ((prefix[o + 3].toInt() and 0xFF) shl 24)
                else ((prefix[o].toInt() and 0xFF) shl 24) or ((prefix[o + 1].toInt() and 0xFF) shl 16) or
                    ((prefix[o + 2].toInt() and 0xFF) shl 8) or (prefix[o + 3].toInt() and 0xFF)
                val ifd = base + u32(base + 4)
                val n = u16(ifd)
                var listOff = -1
                var count = 2
                for (i in 0 until n) {
                    val e = ifd + 2 + i * 12
                    val tag = u16(e)
                    if (tag == 0xB002) listOff = base + u32(e + 8)
                    if (tag == 0xB001) count = u32(e + 8)
                }
                if (listOff > 0) {
                    // 先认标准 MPImageType=0x50000（Gain Map）
                    for (k in 0 until count) {
                        val e = listOff + k * 16
                        val attr = u32(e)
                        if ((attr and 0xFFFFFF) == 0x50000) {
                            val size = u32(e + 4)
                            val start = u32(e + 8)
                            val abs = base + start
                            if (size > 0 && abs >= 0 && abs.toLong() + size <= fileSize) {
                                hit = abs to size
                                break
                            }
                        }
                    }
                    // 厂商未写类型位：按 XMP 声明长度匹配非首帧条目
                    if (hit == null && xmpLen != null) {
                        for (k in 1 until count) {
                            val e = listOff + k * 16
                            val size = u32(e + 4)
                            if (size != xmpLen) continue
                            val start = u32(e + 8)
                            val abs = base + start
                            if (abs >= 0 && abs.toLong() + size <= fileSize) {
                                hit = abs to size
                                break
                            }
                        }
                    }
                }
            }
            hit?.let { return it }
        }
        // 无 MPF：主图 XMP 里 Container:Directory 的 GainMap Item:Length，增益图紧贴文件尾
        if (xmpLen != null) {
            val abs = fileSize - xmpLen
            if (abs in 0 until fileSize) return abs.toInt() to xmpLen
        }
        return null
    }

    private fun indexOf(d: ByteArray, needle: ByteArray, limit: Int): Int {
        val end = minOf(d.size, limit) - needle.size
        var i = 0
        while (i <= end) {
            var j = 0
            while (j < needle.size && d[i + j] == needle[j]) j++
            if (j == needle.size) return i
            i++
        }
        return -1
    }

    private fun findXmp(seg: ByteArray): String? {
        val limit = minOf(seg.size, 512 * 1024)
        val s = String(seg, 0, limit, Charsets.ISO_8859_1)
        val start = s.indexOf("hdrgm:GainMapMax")
        if (start < 0) return null
        return s.substring((start - 2000).coerceAtLeast(0), minOf(s.length, start + 4000))
    }

    private fun attrFloat(xmp: String, name: String): Float? {
        val m = Regex("(?:hdrgm:)?" + Regex.escape(name) + "\\s*=\\s*\"([^\"]+)\"").find(xmp) ?: return null
        return m.groupValues[1].trim().toFloatOrNull()
    }

    /**
     * 把增益图合进底图，得到"该显示的那张"。
     *
     * 解码侧全交给平台（ImageDecoder 给出 base + 增益图 + min/max/gamma/epsilon），
     * 这里只决定怎么落到这块屏幕上：
     *
     *   · 屏幕真能出 HDR（sdrTonemap=false）：增益按面板余量打折后写进 F16 线性扩展色域，
     *     交系统按面板的真实 HDR 余量（本机 4.926x / 1600nit）输出；
     *   · 屏幕出不了（sdrTonemap=true，如面板不支持 HDR 或系统没把窗口拉成 HDR）：
     *     增益全量放出，按 [LIFT_W] 依原亮度分配、[shoulder] 把顶端滚回白点，压进 8bit sRGB。
     */
    private fun compose(base: Bitmap, gm: Gainmap, peak: Float): Bitmap? {
        if (Build.VERSION.SDK_INT < 34) return null
        val full = runCatching { gm.displayRatioForFullHdr }.getOrDefault(1f)
        val minR = runCatching { gm.minDisplayRatioForHdrTransition }.getOrDefault(1f)
        // 屏幕没余量时走 SDR 观感：增益不是给面板"多亮"的，是全量放出来再滚进白点，
        // 所以不按余量打折（打折后中间调只抬几个百分比，看着就是"没反应"）。
        val wgt = if (sdrTonemap) 1f else headroomWeight(peak, full, minR)
        // 不折 sRGB：composeCore 只动线性亮度，输出按 base 自己的色彩空间打标，
        // 折一道 P3→sRGB 会把屏幕能显示的那圈颜色提前裁掉。
        return composeCore(base, gm.gainmapContents, gm.ratioMin, gm.ratioMax, gm.gamma,
            gm.epsilonSdr, gm.epsilonHdr, wgt, peak)
    }

    /** 用缓存里的增益图（[Gm]）给一张底图合成 HDR，比例按整张增益图铺满底图算 */
    private fun composeGm(base: Bitmap, g: Gm, peak: Float): Bitmap? {
        val gc = g.gainmapContents
        if (gc.isRecycled || gc.width <= 0 || gc.height <= 0) return null
        val wgt = if (sdrTonemap) 1f else headroomWeight(peak, g.displayRatioForFullHdr, g.minDisplayRatio)
        return composeCore(base, gc, g.ratioMin, g.ratioMax, g.gamma,
            g.epsilonSdr, g.epsilonHdr, wgt, peak)
    }

    /**
     * 增益图该按几成力度上屏（Gainmap 文档里的 W）。
     *
     * `ratioMin/ratioMax` 是**线性倍数**（1.0 / 3.0），不是 log2；要按文档
     * `L = mix(ln(min), ln(max), G^gamma)`、`D = (B+epsSdr)·e^(L·W) - epsHdr` 来算。
     * W 由屏幕余量和这张图自己的"满血 HDR 需要多少余量"决定：
     * 屏幕余量 >= 满血值就是 1.0（全量），只到 SDR 就是 0（等于不放增益）。
     *
     * 少了这一步，屏幕只有 4.6 倍余量却按 8 倍图去放，暗部会被一起抬起来 ——
     * 观感就是整张发灰、白墙糊成一片、暗处还横着几条亮带。
     */
    private fun headroomWeight(peak: Float, full: Float, minR: Float): Float {
        val f = full.coerceAtLeast(1.0001f)
        val m = minR.coerceIn(1f, f)
        if (f <= m * 1.001f) return 1f
        val num = ln(peak.coerceAtLeast(1.0001f).toDouble()) - ln(m.toDouble())
        val den = ln(f.toDouble()) - ln(m.toDouble())
        return (num / den).coerceIn(0.0, 1.0).toFloat()
    }

    private fun nThreads(): Int = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(2, 4)

    /**
     * 原生融合渲染：把 [src]（ARGB_8888，可带 1.6× 过采样）降采样到 dstW×dstH、可选锐化，
     * 并用增益图 [g] 合成，结果直接写进 [dst]（ARGB_8888 / RGBA_F16）。
     * 公式口径与 [composeCore] 完全一致；返回 false 由调用方退回 Kotlin 实现。
     */
    private fun renderGain(src: Bitmap, dst: Bitmap, dstW: Int, dstH: Int, g: Bitmap,
                           ratioMin: FloatArray, ratioMax: FloatArray, gamma: FloatArray,
                           epsSdr: FloatArray, epsHdr: FloatArray, wgt: Float, peak: Float,
                           sharpenA: Float, gOriginX: Float, gOriginY: Float,
                           gScaleX: Float, gScaleY: Float): Boolean {
        if (!JpegNative.available) return false
        if (src.isRecycled || dst.isRecycled || g.isRecycled) return false
        val gw = g.width
        val gh = g.height
        if (gw <= 0 || gh <= 0) return false
        var maxGain = 1.0
        val gain = Array(3) { ch ->
            val mn = ratioMin.getOrElse(ch) { ratioMin[0] }.toDouble().coerceAtLeast(1e-4)
            val mx = ratioMax.getOrElse(ch) { ratioMax[0] }.toDouble().coerceAtLeast(mn)
            val ga = gamma.getOrElse(ch) { gamma[0] }.toDouble().let { if (it > 0.0) it else 1.0 }
            val lmn = ln(mn)
            val lmx = ln(mx)
            val top = exp(lmx * wgt)
            if (top > maxGain) maxGain = top
            FloatArray(256) { i ->
                val t = (i / 255.0).pow(ga)
                exp((lmn + (lmx - lmn) * t) * wgt).toFloat()
            }
        }
        val curve = ToneCurve(maxGain, peak.toDouble())
        val gPix = if (g.config == Bitmap.Config.ARGB_8888) IntArray(gw * gh).also {
            runCatching { g.getPixels(it, 0, gw, 0, 0, gw, gh) }
        } else null
        val stride = if (gPix == null) g.rowBytes else 0
        val bpp = if (gPix == null && gw > 0 && stride / gw >= 4) 4 else 1
        val gBytes = if (gPix == null) ByteArray(g.byteCount).also {
            runCatching { g.copyPixelsToBuffer(ByteBuffer.wrap(it)) }
        } else null
        if (gPix == null && (gBytes == null || gBytes.isEmpty())) return false
        val eps0 = epsSdr.getOrElse(0) { 0f }
        val epsH = epsHdr.getOrElse(0) { 0f }
        return runCatching {
            JpegNative.process(
                src, dst, dstW, dstH, sharpenA,
                if (gPix != null) 1 else 2, gPix, gBytes, gw, gh, stride, bpp,
                gain[0], gain[1], gain[2], SRGB2LIN, LIFT_W, LIN8,
                curve.lutF, curve.N, curve.peakF,
                eps0, epsH, sdrTonemap,
                gOriginX, gOriginY, gScaleX, gScaleY, nThreads()
            )
        }.getOrDefault(false)
    }

    /**
     * [g] 可以只是增益图里对应那一块（1:1 补丁就是这种情况）。
     * [gScaleX]/[gScaleY] 是"底图 1 像素 = 增益图多少像素"，[gOriginX]/[gOriginY] 是这块
     * 增益图在整张增益图里的左上角坐标；不传就按整张增益图铺满底图算。
     */
    private fun composeCore(base: Bitmap, g: Bitmap,
                            ratioMin: FloatArray, ratioMax: FloatArray, gamma: FloatArray,
                            epsSdr: FloatArray, epsHdr: FloatArray, wgt: Float, peak: Float,
                            gOriginX: Float = 0f, gOriginY: Float = 0f,
                            gScaleX: Float = 0f, gScaleY: Float = 0f,
                            forceF16: Boolean = false): Bitmap? {
        val sdrOut = sdrTonemap && !forceF16
        val w = base.width
        val h = base.height
        val gw = g.width
        val gh = g.height
        if (w <= 0 || h <= 0 || gw <= 0 || gh <= 0) return null
        // 被别处回收了就退出：ART 对"读已回收位图"是 SIGABRT，没有异常可接
        if (base.isRecycled || g.isRecycled) return null

        // 增益只取决于增益图那一个字节：0..255 三个通道各预算一张表。
        // 表里存的是"已经乘过屏幕余量权重 W"的实际倍数（文档：e^(L·W)）。
        var maxGain = 1.0
        val gain = Array(3) { ch ->
            val mn = ratioMin.getOrElse(ch) { ratioMin[0] }.toDouble().coerceAtLeast(1e-4)
            val mx = ratioMax.getOrElse(ch) { ratioMax[0] }.toDouble().coerceAtLeast(mn)
            val ga = gamma.getOrElse(ch) { gamma[0] }.toDouble().let { if (it > 0.0) it else 1.0 }
            val lmn = ln(mn)
            val lmx = ln(mx)
            val top = exp(lmx * wgt)
            if (top > maxGain) maxGain = top
            FloatArray(256) { i ->
                val t = (i / 255.0).pow(ga)
                exp((lmn + (lmx - lmn) * t) * wgt).toFloat()
            }
        }
        val curve = ToneCurve(maxGain, peak.toDouble())

        // 增益图可能是单通道（ALPHA_8）也可能是 ARGB_8888。ARGB 的走 getPixels 读红通道，
        // 免得踩 copyPixelsToBuffer 的通道排列差异（那是按内存布局出的字节，不是 ARGB 顺序）
        val gPix = if (g.config == Bitmap.Config.ARGB_8888) IntArray(gw * gh).also {
            runCatching { g.getPixels(it, 0, gw, 0, 0, gw, gh) }
        } else null
        val stride = if (gPix == null) g.rowBytes else 0
        val bpp = if (gPix == null && gw > 0 && stride / gw >= 4) 4 else 1
        val eps0 = epsSdr.getOrElse(0) { 0f }
        val epsH = epsHdr.getOrElse(0) { 0f }
        // 原生融合快路径：锁像素直写目标位图，多线程 C++ 一次算完；失败再走下面的 Kotlin 循环
        if (JpegNative.available && base.config == Bitmap.Config.ARGB_8888) {
            val dst = runCatching {
                if (sdrOut) Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888, true,
                    base.colorSpace ?: ColorSpace.get(ColorSpace.Named.SRGB))
                else Bitmap.createBitmap(w, h, Bitmap.Config.RGBA_F16, true,
                    ColorSpace.get(ColorSpace.Named.LINEAR_EXTENDED_SRGB))
            }.getOrNull()
            if (dst != null) {
                val ok = renderGain(base, dst, w, h, g, ratioMin, ratioMax, gamma,
                    epsSdr, epsHdr, wgt, peak, 0f, gOriginX, gOriginY, gScaleX, gScaleY)
                if (ok) return dst
                dst.recycle()
            }
        }
        val gBytes = if (gPix == null) ByteArray(g.byteCount).also {
            runCatching { g.copyPixelsToBuffer(ByteBuffer.wrap(it)) }
        } else ByteArray(0)
        if (gPix == null && gBytes.isEmpty()) return null

        val pixels = IntArray(w * h)
        base.getPixels(pixels, 0, w, 0, 0, w, h)

        // 直接写半精度（Short）而不是 Float：Bitmap.copyPixelsFromBuffer 只认
        // ByteBuffer / ShortBuffer / IntBuffer，传 FloatBuffer 一定抛
        // "unsupported Buffer subclass" —— 这也是之前 JPG HDR 整图/放大块一直
        // 悄悄退回 SDR 的原因。半精度按 Skia 的 RGBA_F16 内存布局存，原生序。
        // 屏幕不出 HDR 时（sdrTonemap）目标是 8bit：下面直接算进 IntArray 上屏。
        // 以前是先整块写成半精度、再单线程把 680 万像素翻一遍 —— 那第二遍就是
        // HDR 补丁 2.2 秒的主项（同一块 SDR 补丁只要 0.25 秒）。
        val out8: IntArray? = if (sdrOut) IntArray(w * h) else null
        val out = if (sdrOut) ShortArray(0) else ShortArray(w * h * 4)

        // 增益图比底图小得多（大疆 8K 的只有 1224 宽，约 1/6.3；ISO 21496 允许到 1/8）。
        // 以前每个输出像素直接取最近的那一格增益 —— 放大后整片墙、天空、屋檐上都是
        // 6~8px 的方块，看着就是"马赛克"。增益图本身是平滑的亮度系数，按像素中心
        // 做双线性即可（平台 Gainmap 也是这么插值的）。
        val sx = if (gScaleX > 0f) gScaleX else gw.toFloat() / w
        val sy = if (gScaleY > 0f) gScaleY else gh.toFloat() / h
        val cx0 = IntArray(w)
        val cx1 = IntArray(w)
        val cw = FloatArray(w)
        for (x in 0 until w) {
            val fx = (x + 0.5f) * sx - 0.5f - gOriginX
            val fl = floor(fx.toDouble())
            val a = fl.toInt()
            cx0[x] = a.coerceIn(0, gw - 1)
            cx1[x] = (a + 1).coerceIn(0, gw - 1)
            cw[x] = (fx - fl).toFloat().coerceIn(0f, 1f)
        }

        // 按行分带多线程合成：这块在 1:1 补丁上是 500~800 万像素的纯浮点运算，
        // 单线程跑就是 400~600ms —— 也就是"放大后滑动，补丁一秒才回来"的主项。
        // 行与行之间只写 out 自己那一段（互不重叠），读的 cx0/cx1/cw/pixels/gain 都是只读，
        // 所以按带切分没有共享写，收尾再 copyPixelsFromBuffer 即可。
        val lift = sdrOut
        val o8 = out8
        runBandsRange(h) { yFrom, yTo ->
        var o = yFrom * w * 4
        var seed = (w * 31 + h * 17 + 0x9E37 + yFrom * 7919).toInt()
        for (y in yFrom until yTo) {
            val fy = (y + 0.5f) * sy - 0.5f - gOriginY
            val fl = floor(fy.toDouble())
            val j = fl.toInt()
            val ty = (fy - fl).toFloat().coerceIn(0f, 1f)
            val ya = j.coerceIn(0, gh - 1)
            val yb = (j + 1).coerceIn(0, gh - 1)
            val rowA = ya * stride
            val rowB = yb * stride
            val pixA = ya * gw
            val pixB = yb * gw
            for (x in 0 until w) {
                val xa = cx0[x]
                val xb = cx1[x]
                val tx = cw[x]
                val gv: Float
                if (gPix != null) {
                    val a00 = (gPix[pixA + xa] shr 16) and 0xFF
                    val a10 = (gPix[pixA + xb] shr 16) and 0xFF
                    val b00 = (gPix[pixB + xa] shr 16) and 0xFF
                    val b10 = (gPix[pixB + xb] shr 16) and 0xFF
                    val top = a00 + (a10 - a00) * tx
                    val bot = b00 + (b10 - b00) * tx
                    gv = top + (bot - top) * ty
                } else {
                    val iA0 = rowA + xa * bpp
                    val iA1 = rowA + xb * bpp
                    val iB0 = rowB + xa * bpp
                    val iB1 = rowB + xb * bpp
                    val a00 = if (iA0 < gBytes.size) gBytes[iA0].toInt() and 0xFF else 0
                    val a10 = if (iA1 < gBytes.size) gBytes[iA1].toInt() and 0xFF else 0
                    val b00 = if (iB0 < gBytes.size) gBytes[iB0].toInt() and 0xFF else 0
                    val b10 = if (iB1 < gBytes.size) gBytes[iB1].toInt() and 0xFF else 0
                    val top = a00 + (a10 - a00) * tx
                    val bot = b00 + (b10 - b00) * tx
                    gv = top + (bot - top) * ty
                }
                // 增益按小数查表（前后两格线性插值）。只取整格的话，0.4% 一格在
                // 大面积平色上就是一条看得见的横带。
                val gf = gv.coerceIn(0f, 255f)
                val gi = gf.toInt()
                val gi1 = if (gi < 255) gi + 1 else 255
                val gt = gf - gi
                val gt0 = 1f - gt

                val c = pixels[y * w + x]
                // 文档：D = (B + epsSdr)·e^(L·W) - epsHdr。g 表里已经含着 W。
                // 屏幕没有 HDR 余量时（sdrTonemap），亮部不再吃增益：全量增益会把
                // 232~255 整段推到白点以上，之后肩部怎么设计都只能把它们挤在 250~255
                // 这 6 级里（实测亮部局部对比掉 66%，看着就是"开了 HDR 反而糊"）。
                val wv = if (lift) LIFT_W[(c shr 8) and 0xFF] else 1f
                val gr = gain[0][gi] * gt0 + gain[0][gi1] * gt
                val ggg = gain[1][gi] * gt0 + gain[1][gi1] * gt
                val gb = gain[2][gi] * gt0 + gain[2][gi1] * gt
                val r = (SRGB2LIN[(c shr 16) and 0xFF] + eps0) * (1f + (gr - 1f) * wv) - epsH
                val gg = (SRGB2LIN[(c shr 8) and 0xFF] + eps0) * (1f + (ggg - 1f) * wv) - epsH
                val b = (SRGB2LIN[c and 0xFF] + eps0) * (1f + (gb - 1f) * wv) - epsH
                // 减 epsHdr 后可能到负值，curve.map 会归零
                // 再抖一点噪：8bit 底图乘上增益后，平整的天空/墙面上那点台阶会被放大成
                // 一条条横带（就是"异常光斑"）。三角分布抖动把台阶打散，肉眼就顺了。
                seed = seed * 1103515245 + 12345
                val d1 = ((seed ushr 8) and 0xFFFF) / 65536f
                seed = seed * 1103515245 + 12345
                val d2 = ((seed ushr 8) and 0xFFFF) / 65536f
                val dn = (d1 - d2) * 0.0047f
                val mr = curve.map(r) * (1f + dn)
                val mg = curve.map(gg) * (1f + dn)
                val mb = curve.map(b) * (1f + dn)
                if (o8 != null) {
                    // 一步到位：肩部 → 8bit，省掉半精度往返和整块第二遍遍历
                    o8[y * w + x] = (0xFF shl 24) or
                        (lin8(shoulder(mr)) shl 16) or
                        (lin8(shoulder(mg)) shl 8) or
                        lin8(shoulder(mb))
                } else {
                    out[o] = h2s(mr)
                    out[o + 1] = h2s(mg)
                    out[o + 2] = h2s(mb)
                    out[o + 3] = ONE_HALF
                }
                o += 4
            }
        }
        }

        if (o8 != null) {
            // 屏幕此刻并不在高动态输出（hdrSdrRatio == 1）：F16 里 >1.0 的亮部会被系统
            // 整段压回 SDR，看着就是"切了 HDR 没反应"。所以直接把增益落进 8bit，
            // 高光走软肩滚到白。合成时已经写好，这里只管上屏。
            // 按源色彩空间打标（P3 图就出 P3 位图，不再统一折成 sRGB）
            val sdr = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888, true,
                base.colorSpace ?: ColorSpace.get(ColorSpace.Named.SRGB))
            sdr.setPixels(o8, 0, w, 0, 0, w, h)
            return sdr
        }

        val target = Bitmap.createBitmap(
            w, h, Bitmap.Config.RGBA_F16, true,
            ColorSpace.get(ColorSpace.Named.LINEAR_EXTENDED_SRGB)
        )
        runCatching { target.copyPixelsFromBuffer(ShortBuffer.wrap(out)) }
            .onFailure {
                target.recycle()
                return null
            }
        return target
    }

    /**
     * 屏幕此刻到底有没有在高动态输出，决定 HDR 档是 F16 真 HDR 还是 8bit 软肩回退。
     *
     * 窗口有没有按 HDR 上屏（ViewerActivity 申请了 COLOR_MODE_HDR 时置位）。
     *
     * 实测（OPPO Pad Mini / SDK 37）：窗口设 COLOR_MODE_HDR 后，SurfaceFlinger 里这层的
     * dataspace 会变成扩展色域（0x188a0000）、current/desired hdr-sdr ratio = 4.926/5，
     * 面板 1600nit 的余量是真开出来的。之前几轮判断"这层恒为 V0_SRGB"看到的是同名的
     * 旧/不可见图层，所以把 sdrTonemap 写死成了 true，HDR 档一直是 8bit 模拟 ——
     * 这就是"点了 HDR 和没点一样"的根因。
     */
    @Volatile
    var hdrWindow: Boolean = false

    fun syncDisplayHdr(context: Context) {
        val f = forceTonemap
        if (f >= 0) {
            sdrTonemap = f == 1
            return
        }
        // 窗口申请了 COLOR_MODE_HDR + 面板支持 HDR：走 F16 线性扩展色域，>1.0 的高光交给
        // 系统按面板余量上屏。不能拿 `hdrSdrRatio` 卡：刚进页面时窗口还没出第一帧，
        // ratio 报 1.0（实测 isHdr=true ratio=1.0），等窗口上屏后才是 4.926 ——
        // 那时候早就已经按 8bit 解完一轮了（正是"刚进来开 HDR 没差别"的根源）。
        val live = hdrWindow && runCatching {
            val d = context.getSystemService(android.hardware.display.DisplayManager::class.java)
                ?.getDisplay(android.view.Display.DEFAULT_DISPLAY)
            val types = d?.hdrCapabilities?.supportedHdrTypes
            types != null && types.isNotEmpty()
        }.getOrDefault(false)
        sdrTonemap = !live
    }

    /** 屏幕没有 HDR 余量：增益直接压进 8bit（见 composeCore） */
    @Volatile
    var sdrTonemap: Boolean = true

    /** 调试用：-1 跟随屏幕；0 强制 F16；1 强制 8bit 回退（`--ez tonemap true/false`） */
    @Volatile
    var forceTonemap: Int = -1

    /**
     * 高光软肩：只把**真正超出白点**的那一点点滚回来，其余原样。
     *
     * 起点之所以抬到 0.94（≈sRGB 251）、上限定在 0.995（≈254），是因为原来的
     * 0.82→0.94 把 232~255 这 24 级灰阶硬塞进 14 级：白墙、天花板的纹理全被压平，
     * 放大到 1:1 时 HDR 反而比 SDR 糊（实测高光区局部对比 -17.9%）。
     * 现在 0.94 以下一根手指都不碰，只有 251 以上才滚，亮部细节和 SDR 一致。
     */
    private fun shoulder(v: Float): Float {
        if (v <= 0f) return 0f
        if (v <= 0.94f) return v
        return 0.94f + 0.055f * (1f - exp((-(v - 0.94f) / 0.06f).toDouble())).toFloat()
    }

    /** 线性光 → sRGB 8bit（表查，逐像素 pow 太贵） */
    private fun lin8(v: Float): Int {
        val x = v.coerceIn(0f, 1f)
        val i = (x * 4095f).toInt()
        return LIN8[i]
    }

    private val LIN8 = IntArray(4096) { i ->
        val v = i / 4095.0
        val e = if (v <= 0.0031308) 12.92 * v else 1.055 * Math.pow(v, 1.0 / 2.4) - 0.055
        (e * 255.0 + 0.5).toInt().coerceIn(0, 255)
    }

    /** 半精度位型 → Float，只给 SDR 落盘那一步用 */
    private fun h2f(h: Short): Float {
        val u = h.toInt() and 0xFFFF
        val sign = if (u and 0x8000 != 0) -1f else 1f
        val e = (u shr 10) and 0x1F
        val m = u and 0x3FF
        val v = when {
            e == 0 -> (m / 1024f) * Math.pow(2.0, -14.0).toFloat()
            e == 31 -> if (m == 0) Float.POSITIVE_INFINITY else Float.NaN
            else -> (1 + m / 1024f) * Math.pow(2.0, (e - 15).toDouble()).toFloat()
        }
        return sign * v
    }

    /** 1.0 的半精度位型 */
    private val ONE_HALF: Short = 0x3C00.toShort()

    /** Float → IEEE754 半精度位型（就近舍入）。合成曲线的输入是线性光，范围 0..几十，够用 */
    private fun h2s(f: Float): Short {
        val x = java.lang.Float.floatToRawIntBits(f)
        val sign = (x ushr 16) and 0x8000
        if (x and 0x7FFFFFFF == 0) return sign.toShort()
        var e = ((x ushr 23) and 0xFF) - 127 + 15
        var m = x and 0x7FFFFF
        if (e >= 0x1F) return (sign or 0x7C00).toShort()          // Inf / NaN
        if (e <= 0) {
            if (e < -10) return sign.toShort()                     // 归零
            m = m or 0x800000
            val shift = 14 - e
            var h = m ushr shift
            if ((m ushr (shift - 1)) and 1 == 1) h += 1
            return (sign or (h and 0x3FF)).toShort()
        }
        var h = (e shl 10) or (m ushr 13)
        if (m and 0x1FFF > 0x1000) h += 1
        if (h and 0x7C00 == 0x7C00) return (sign or 0x7BFF).toShort()  // 舍入到 Inf 就夹到最大
        return (sign or h).toShort()
    }

    // ------------------------------------------------------------ 1:1 局部解码

    /**
     * 取原图里正立坐标系 (x,y,w,h) 这一块，解成 dstW×dstH。
     *
     * JPEG 这条用平台的 BitmapRegionDecoder：它只解这一段 DCT 块，不用把 8K 整图拉进内存。
     * 代价是它不认 EXIF 方向，所以这里自己做三件事：
     * 把正立矩形换算回容器（raw）矩形 → 解这一块 → 按方向把这块转正 → 缩放到目标尺寸。
     *
     * HDR 模式（Ultra HDR）另外把增益图对应的一小块裁出来合上去，观感和整图预览一致。
     */
    fun decodeRegion(context: Context, uri: Uri, x: Int, y: Int, w: Int, h: Int,
                     dstW: Int, dstH: Int, hdr: Boolean, peak: Float,
                     filterAnchor: Boolean = false, p3: Boolean = false): Bitmap? =
        decodeRegionRaw(context, uri, x, y, w, h, dstW, dstH, hdr, peak, filterAnchor, p3)

    private fun decodeRegionRaw(context: Context, uri: Uri, x: Int, y: Int, w: Int, h: Int,
                                dstW: Int, dstH: Int, hdr: Boolean, peak: Float,
                                filterAnchor: Boolean = false, p3: Boolean = false): Bitmap? {
        if (hdr) syncDisplayHdr(context)
        val s = source(context, uri) ?: return null
        val dec = s.brd
        android.util.Log.d("JpegPhase", "region req hdr=$hdr filter=$filterAnchor gpu=${gpuGainmapHdr()} dst=${dstW}x${dstH} cs=${s.cs?.name} o=${s.orient}")
        val rw = dec.width
        val rh = dec.height
        if (rw <= 0 || rh <= 0) return null
        val o = s.orient
        val swap = o >= 5
        val W = if (swap) rh else rw
        val H = if (swap) rw else rh

        val ox0 = x.coerceIn(0, W - 1)
        val oy0 = y.coerceIn(0, H - 1)
        val ox1 = (x + w).coerceIn(ox0 + 1, W)
        val oy1 = (y + h).coerceIn(oy0 + 1, H)

        // 正立矩形 → 容器矩形（每种方向都是轴对齐的，取两个角即可）
        val p0 = rawPoint(o, rw, rh, ox0, oy0)
        val p1 = rawPoint(o, rw, rh, ox1 - 1, oy1 - 1)
        val cl = min(p0[0], p1[0])
        val ct = min(p0[1], p1[1])
        val cr = max(p0[0], p1[0]) + 1
        val cb = max(p0[1], p1[1]) + 1

        // 目标尺寸在容器方向上的对应值（转 90° 的图是反的）
        val dstRawW = if (swap) dstH else dstW
        val dstRawH = if (swap) dstW else dstH
        var sample = 1
        while (sample * 2 <= min((cr - cl) / max(1, dstRawW), (cb - ct) / max(1, dstRawH))) {
            sample *= 2
        }
        val tBrd = System.currentTimeMillis()
        // 明确要软件位图：不指定的话 BRD 默认给 HARDWARE。硬件位图省内存、画得快，
        // 但和底图（ARGB_8888）在同一条绘制链上混着用，两条不同的采样/色彩路径会在
        // "补丁边界"留下一条看得见的亮度接缝；而且 HARDWARE 位图读不了像素，
        // HDR 合成那条路也得先拷回来。统一成 ARGB_8888。
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
            // 必须 true：硬件位图要求 immutable，这一位是"请给我软件位图"的唯一可靠开关
            // （API 37 的 BitmapRegionDecoder 默认会给 HARDWARE，inPreferredConfig 单独写不管用）
            inMutable = true
        }
        val decoded = runCatching {
            dec.decodeRegion(Rect(cl, ct, cr, cb), opts)
        }.getOrNull() ?: run {
            // 缓存里的解码器可能因为文件被换掉而失效：丢掉，下次重建
            dropSource(s)
            return null
        }
        // 这版系统不管怎么设 Options 都给 HARDWARE 位图。硬件位图和底图(ARGB_8888)
        // 走两条不同的采样/上屏路径，缩放插值也不一样，边界上会留一条看得见的亮度接缝；
        // 而且 HARDWARE 读不了像素，HDR 合成那条路根本没法算。统一换回软件位图。
        val rawCrop = toSoftware(decoded)
        runCatching { rawCrop.setHasAlpha(false) }
        // 平台的 BitmapRegionDecoder 对 Ultra HDR JPEG 会在裁切块上自己挂一张增益图。
        // 增益图由本函数按 hdr 明确管理：SDR 档绝不能残留（窗口恒为 HDR 色彩模式，残留会让
        // SDR 补丁在屏幕上被 HWUI 再提亮一次，放大态切换 SDR 就看到一块亮矩形）；
        // HDR 档则挂我们自己裁好的那一小块。先把平台给的摘掉，统一口径。
        runCatching { rawCrop.setGainmap(null) }

        val tRot = System.currentTimeMillis()

        // BRD 不认 ICC：解出来的块一律标着 sRGB，数值其实是 P3。
        // 把源图的色域标补上，补丁和底图才在同一套颜色坐标里 —— 否则放大那一瞬间颜色会跳。
        // 统一到平台标准 sRGB（Named），不用 ICC profile 对象：
        // ICC 与 Named 在 Skia 里是两条转换路径，补丁和底图各走一条，同一处像素
        // 在屏幕上会差 14 级亮度，放大时就出现一块"更亮的矩形"。
        s.cs?.let { cs ->
            val std = if (cs.isSrgb) ColorSpace.get(ColorSpace.Named.SRGB) else cs
            runCatching { rawCrop.setColorSpace(std) }
        }

        // 增益图只有几百分之一的像素量：按 uri 缓存一份（以前每块补丁都整图小解一次，白烧 200ms）
        val gmh = if (hdr && Build.VERSION.SDK_INT >= 34) gainmapFor(context, uri) else null
        // 整图那条线是 compose(toSrgb(src0), gm, peak)：先让 Skia 把 Display P3 折进 sRGB
        // 再进线性计算。补丁以前漏了这一步 —— resample/filter 新建的是默认 sRGB 位图、
        // getPixels 取的又是原始样本值，等于拿 sRGB 的 EOTF 去读 P3 编码，放大后补丁
        // 比底图艳、天空发蓝。真 SDR 图（没有增益图）不折，保持原 ICC 交给绘制层转换。
        val tSrgb = System.currentTimeMillis()
        // 补丁不再折 sRGB：和底图用同一套原色坐标、输出同样标 P3。
        // 否则"适屏是 P3、一放大会变 sRGB"，拖动时颜色会当场跳一下。
        val srgbSrc = rawCrop
        val tRes = System.currentTimeMillis()
        // 1:1 补丁本来就该原样上屏：解码出来的块和要的尺寸只差一两个像素（区域取整造成），
        // 以前照样走一遍"面积平均"重采样 —— 一块 6.5M 像素要 2 秒，这段时间屏幕上一直是
        // 被拉伸的底图，看着就是"放到最大还是糊"。差这么点时直接认这块，1 像素的拉伸肉眼为零。
        val sameSize = sample == 1 && srgbSrc.width > 0 &&
            kotlin.math.abs(srgbSrc.width - dstW) <= 2 &&
            kotlin.math.abs(srgbSrc.height - dstH) <= 2
        // 有增益图还得合成，那条路照旧；没有增益图就是纯 SDR 块，直接交出去。
        if (sameSize && o <= 1 && gmh == null) {
            android.util.Log.d("JpegPhase", "patch ${dstW}x${dstH} sdr early cs=${srgbSrc.colorSpace?.name}")
            if (srgbSrc !== rawCrop) rawCrop.recycle()
            return srgbSrc
        }
        // 先缩到目标尺寸、再转正那张小的：老顺序是"把整块 16.9M 先转正（一次 61MB 大位图分配
        // +一遍读写）再缩到 7.2M"，实测转正 220ms + 重采样 442ms；换成先缩后转，
        // 同一块只剩 一次读16.9M写7.2M + 7.2M 的旋转，合计 ~240ms。
        val base = if (sameSize && o <= 1) srgbSrc else resampleOrient(srgbSrc, o, dstW, dstH)
        // resampleOrient 永远新建一张：成功返回新图，失败返回 null（下面的兜底日记会看到）
        // 1:1 直通时 base 就是 srgbSrc 本身，别把它当中间产物回收掉
        if (srgbSrc !== rawCrop && base !== srgbSrc) srgbSrc.recycle()
        if (base == null) {
            rawCrop.recycle()
            return null
        }
        if (base !== rawCrop) rawCrop.recycle()
        if (gmh == null) return base

        val g = gmh.gainmapContents
        val gx0 = (ox0.toLong() * g.width / W).toInt().coerceIn(0, g.width - 1)
        val gy0 = (oy0.toLong() * g.height / H).toInt().coerceIn(0, g.height - 1)
        val gx1 = ((ox1.toLong() * g.width + W - 1) / W).toInt().coerceAtMost(g.width)
        val gy1 = ((oy1.toLong() * g.height + H - 1) / H).toInt().coerceAtMost(g.height)
        val cgw = max(1, gx1 - gx0)
        val cgh = max(1, gy1 - gy0)
        val gcrop = runCatching {
            Bitmap.createBitmap(g, gx0, gy0, cgw, cgh)
        }.getOrNull() ?: return base
        // 查看器 1:1 补丁：Android 14+ 且屏幕 HDR 真开出来时，把裁好的增益图挂回 8bit 底图
        // 交 HWUI 实时合成，和整图/预览/Apple HEIC 走同一套平台 Gainmap 路径。
        // 滤镜锚定（filterAnchor）必须走 CPU F16 锚定，不能混进来。
        if (!filterAnchor && gpuGainmapHdr()) {
            val attached = runCatching { attachGainmapTo(base, gmh.gm, gcrop) }.getOrDefault(false)
            if (attached) {
                android.util.Log.d("JpegPhase", "patch ${dstW}x${dstH} gmCrop=${cgw}x${cgh} gpu gainmap")
                return base
            }
            android.util.Log.w("JpegPhase", "patch ${dstW}x${dstH} gpu gainmap attach failed, fallback cpu")
        }
        // 平台 Gainmap 不可用时的 CPU 回退；滤镜锚定也走这条。
        // 合成失败就退回 SDR 块：总比这块补丁整个丢掉、放大后一直糊强。
        val full = gmh.displayRatioForFullHdr
        val minR = gmh.minDisplayRatio
        val wgt = if (sdrTonemap) 1f else headroomWeight(peak, full, minR)
        val out = runCatching {
            composeCore(base, gcrop, gmh.ratioMin, gmh.ratioMax, gmh.gamma,
                gmh.epsilonSdr, gmh.epsilonHdr, wgt, peak,
                gScaleX = cgw.toFloat() / dstW, gScaleY = cgh.toFloat() / dstH)
        }.getOrNull()
        if (gcrop !== g) gcrop.recycle()
        if (out != null) {
            if (filterAnchor) {
                val anchored = runCatching { anchorGainScene(base, out, p3) }.getOrNull()
                if (anchored != null) {
                    out.recycle()
                    if (!base.isRecycled) base.recycle()
                    android.util.Log.d("JpegPhase", "patch ${dstW}x${dstH} gmCrop=${cgw}x${cgh} anchored=${anchored.config}")
                    return anchored
                }
                // 锚定失败：退回 SDR 底图补丁，与预览/另存的统一兜底一致（不返回未锚定的增益块）
                out.recycle()
                return base
            }
            // 1:1 直通时 base 可能就是缓存里的位图，别当中间产物回收
            if (out !== base && base !== rawCrop) base.recycle()
            android.util.Log.d("JpegPhase", "patch ${dstW}x${dstH} gmCrop=${cgw}x${cgh} composed=${out.config}")
            return out
        }
        android.util.Log.w("JpegPhase", "patch ${dstW}x${dstH} 合成失败，退回 SDR 块")
        return base
    }

    // ------------------------------------------------------------ 按 uri 缓存

    /**
     * 一块 1:1 补丁原来要走三趟文件：`openFd` → `BitmapRegionDecoder.newInstance`（重读文件头）
     * → `orientationOf`（再开一次流读 64KB）。平移换块时这三趟加起来占了一半时间，
     * 屏幕就一直露着被拉伸的底图 —— "放大后解析力不足"的主因其实是**补丁来得太慢**。
     * 这里按 uri 留一份解码器 + 方向，换块只做 decodeRegion 本身。
     */
    private class Src(val key: String, val brd: BitmapRegionDecoder, val orient: Int,
                      val cs: ColorSpace?)

    @Volatile
    private var srcCache: Src? = null
    private val srcLock = Any()

    private fun source(context: Context, uri: Uri): Src? {
        val key = uri.toString()
        srcCache?.let { if (it.key == key) return it }
        synchronized(srcLock) {
            srcCache?.let { if (it.key == key) return it }
            val dec = runCatching {
                val pfd = HeifLoader.openFd(context, uri) ?: return null
                // newInstance 内部会 dup 一份 fd，关掉 pfd 不影响它
                pfd.use { BitmapRegionDecoder.newInstance(it.fileDescriptor, false) }
            }.getOrNull() ?: return null
            val o = orientationOf(context, uri)
            // 源图 ICC（P3 / sRGB）：补丁块要补上这个色域标，否则和底图不是一套坐标
            val cs = colorSpaceOf(context, uri)
            srcCache?.let { runCatching { it.brd.recycle() } }
            return Src(key, dec, o, cs).also { srcCache = it }
        }
    }

    private fun dropSource(s: Src) {
        synchronized(srcLock) {
            if (srcCache === s) srcCache = null
            runCatching { s.brd.recycle() }
        }
    }

    /** Ultra HDR 增益图（含元数据）按 uri 缓存一份；[own] 是自持的一份增益图，几 MB */
    private class Gm(val key: String, private val holder: Bitmap?, val gm: Gainmap,
                     private val own: Bitmap?) {
        val ratioMin: FloatArray get() = gm.ratioMin
        val ratioMax: FloatArray get() = gm.ratioMax
        val gamma: FloatArray get() = gm.gamma
        val epsilonSdr: FloatArray get() = gm.epsilonSdr
        val epsilonHdr: FloatArray get() = gm.epsilonHdr
        val displayRatioForFullHdr: Float
            get() = runCatching { gm.displayRatioForFullHdr }.getOrDefault(1f)
        val minDisplayRatio: Float
            get() = runCatching { gm.minDisplayRatioForHdrTransition }.getOrDefault(1f)
        val gainmapContents: Bitmap get() = own ?: gm.gainmapContents

        fun release() {
            holder?.takeIf { !it.isRecycled }?.recycle()
            own?.takeIf { !it.isRecycled }?.recycle()
        }
    }

    /** 增益图小缓存（当前页 + 左右邻居）：翻回来加 1:1 补丁时不用再解一遍主图 */
    private val gmCache = android.util.LruCache<String, Gm>(3)

    /**
     * 增益图解码长边。3840 → 增益图 1920×1080，正好是原增益图（3840×2160）的一半。
     */
    private val GAIN_DECODE_DIM = 3840

    /**
     * 增益图的"兜底"构建：把主图再解一遍（3840 长边，约 450ms）只为了拿那张增益图。
     * 正常情况下全图解码时已经由 [cacheGainmapFrom] 缓存好了，只有缓存被挤掉、
     * 或者从别处直接要 1:1 补丁时才会走到这里。
     */
    private fun gainmapFor(context: Context, uri: Uri): Gm? {
        val key = uri.toString()
        gmCache.get(key)?.let { return it }
        // 增益图分辨率决定 HDR 提亮算得准不准。以前按 1200 长边解，增益只剩 600×337，
        // 相对原图的 3840×2160 是 1/6.4；把原增益降采样到这个尺寸再放大回去实测：
        // 全图平均差 7/255，强边缘处差 17/255 —— 边缘的提亮量整体错位，放大到 1:1 就是"软"。
        // 解到 3840 长边（增益 1920×1080），同一处误差降到 10/255。
        // 再往上要整张 8K 进内存（132MB），不值：增益本身是平滑的亮度系数，2 倍上采样看不出来。
        val holder = decodeBitmap(context, uri, GAIN_DECODE_DIM, sharpenIt = false, overSample = false) ?: return null
        val g = gainmapOf(holder) ?: run { holder.recycle(); return null }
        val c = runCatching { g.gainmapContents }.getOrNull()
        if (c == null || c.width <= 0 || c.height <= 0) {
            holder.recycle()
            return null
        }
        // 增益图必须和底图同向。90° 这类方向下系统有时仍给容器方向（横着的那张）：
        // 直接拿去合成，增益整幅错位 90°，亮部拿到的是别处的增益 —— 要么被推过白点、
        // 要么该亮的地方不亮，观感就是"开了 HDR 反而糊"。这里按底图方向统一成竖/横。
        val o = runCatching { source(context, uri)?.orient ?: 1 }.getOrDefault(1)
        val oriented = if (o >= 5 && c.width > c.height) runCatching {
            val m = android.graphics.Matrix().apply { postRotate(90f) }
            Bitmap.createBitmap(c, 0, 0, c.width, c.height, m, true)
        }.getOrNull() else null
        // 自己抄一份出来：holder 是整张 3840 的位图（33MB），只为托住增益图而常驻太亏。
        // 抄完 holder 立刻回收，缓存里只留 1920×1080 这一张（8MB）。
        val own = oriented
            ?: runCatching { c.copy(c.config ?: Bitmap.Config.ARGB_8888, false) }.getOrNull()
        android.util.Log.d("JpegPhase", "gm orient=$o raw=${c.width}x${c.height} " +
            "own=${own?.width}x${own?.height}")
        if (own != null && holder !== c) holder.recycle()
        // 没抄成（copy 失败）就只能继续攥着 holder，不然增益图会跟着失效
        val gm = Gm(key, if (own == null) holder else null, g, own)
        gmCache.put(key, gm)
        return gm
    }

    /**
     * 全图解码拿到的增益图直接抄一份缓存：少解一整张主图（450~600ms）。
     * 方向处理与 [gainmapFor] 保持一致。
     */
    private fun cacheGainmapFrom(context: Context, uri: Uri, g: Gainmap) {
        val key = uri.toString()
        if (gmCache.get(key) != null) return
        val c = runCatching { g.gainmapContents }.getOrNull() ?: return
        if (c.isRecycled || c.width <= 0 || c.height <= 0) return
        val o = runCatching { orientationOf(context, uri) }.getOrDefault(1)
        val oriented = if (o >= 5 && c.width > c.height) runCatching {
            val m = android.graphics.Matrix().apply { postRotate(90f) }
            Bitmap.createBitmap(c, 0, 0, c.width, c.height, m, true)
        }.getOrNull() else null
        val own = oriented
            ?: runCatching { c.copy(c.config ?: Bitmap.Config.ARGB_8888, false) }.getOrNull()
            ?: return
        gmCache.put(key, Gm(key, null, g, own))
        android.util.Log.d("JpegPhase", "gm cached ${own.width}x${own.height} o=$o")
    }

    /** 正立坐标 → 容器坐标（EXIF 八种方向） */
    private fun rawPoint(o: Int, rw: Int, rh: Int, ox: Int, oy: Int): IntArray = when (o) {
        2 -> intArrayOf(rw - 1 - ox, oy)
        3 -> intArrayOf(rw - 1 - ox, rh - 1 - oy)
        4 -> intArrayOf(ox, rh - 1 - oy)
        5 -> intArrayOf(oy, ox)
        6 -> intArrayOf(oy, rh - 1 - ox)
        7 -> intArrayOf(rw - 1 - oy, rh - 1 - ox)
        8 -> intArrayOf(rw - 1 - oy, ox)
        else -> intArrayOf(ox, oy)
    }

    /**
     * 缩小到目标尺寸：先按整数倍 0.5 逐级降（Skia 在正好 0.5 时就是 2x2 平均，
     * 不丢高频也不混叠），剩下 1~2 倍的零头用双三次（Catmull-Rom）重采样。
     *
     * 之前一步 createScaledBitmap 直接把 0.58 倍交给 Skia 的 2 抽头双线性，
     * 高频被砍掉一大半 —— 放大后"不够锐"主要就是这一步。
     */
    /**
     * 把 HARDWARE 位图换成软件位图。
     *
     * 这版系统的 BitmapRegionDecoder 无视 inPreferredConfig / inMutable，一律给 HARDWARE，
     * 而 `copy(ARGB_8888, false)` 也照样返回 HARDWARE。硬件位图有两个硬伤：
     *   1) 读不了像素 —— HDR 合成（getPixels）根本没法跑；
     *   2) 和软件底图走两套不同的采样路径，放大/缩小时插值不同，补丁边界会留一条亮度接缝。
     * 所以用 Canvas 画一遍拿软件副本；画不动（软件 Canvas 不收硬件位图）就退回原图。
     */
    private fun toSoftware(bmp: Bitmap): Bitmap {
        if (bmp.config != Bitmap.Config.HARDWARE) return bmp
        val cs = bmp.colorSpace ?: ColorSpace.get(ColorSpace.Named.SRGB)
        val w = bmp.width
        val h = bmp.height

        // 1) copy 成可写软件位图（有些实现只有 mutable 才会真的换下来）
        runCatching { bmp.copy(Bitmap.Config.ARGB_8888, true) }.getOrNull()?.let { c ->
            android.util.Log.d("JpegPhase", "toSoft copy mutable -> ${c.config}")
            if (c.config != Bitmap.Config.HARDWARE) { bmp.recycle(); return c }
            c.recycle()
        }
        // 2) 子集创建
        runCatching { Bitmap.createBitmap(bmp, 0, 0, w, h) }.getOrNull()?.let { c ->
            android.util.Log.d("JpegPhase", "toSoft subset -> ${c.config}")
            if (c !== bmp && c.config != Bitmap.Config.HARDWARE) { bmp.recycle(); return c }
            if (c !== bmp) c.recycle()
        }
        // 3) 逐像素读回
        val out = runCatching {
            Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888, true, cs)
        }.getOrNull() ?: return bmp
        val px = IntArray(w * h)
        val r = runCatching { bmp.getPixels(px, 0, w, 0, 0, w, h) }
        android.util.Log.d("JpegPhase", "toSoft getPixels ok=${r.isSuccess} msg=${r.exceptionOrNull()?.message}")
        if (r.isFailure) { out.recycle(); return bmp }
        out.setPixels(px, 0, w, 0, 0, w, h)
        bmp.recycle()
        return out
    }

    private fun resample(src: Bitmap, dstW: Int, dstH: Int): Bitmap {
        if (src.width == dstW && src.height == dstH) return src
        if (src.width < dstW || src.height < dstH) {
            // 只有小数舍入才会走到这里，直接交给 Skia 补这点零头
            return Bitmap.createScaledBitmap(src, dstW, dstH, true)
        }
        var cur = src
        while (cur.width >= dstW * 2 && cur.height >= dstH * 2) {
            val nb = Bitmap.createScaledBitmap(cur, cur.width / 2, cur.height / 2, true)
            if (cur !== src) cur.recycle()
            cur = nb
        }
        if (cur.width == dstW && cur.height == dstH) return cur
        // 缩小用"面积平均"（每个输出格子按源像素的实际覆盖面积加权求和）：
        // 这就是理想的重采样滤波，抽头只有 2~3 个，比双三次快一个量级。
        // 放大（只会是 1.0 出头的小数舍入）才用双三次。
        val out = if (cur.width >= dstW && cur.height >= dstH) {
            filter(cur, dstW, dstH, true)
        } else {
            filter(cur, dstW, dstH, false)
        }
        if (cur !== src) cur.recycle()
        return out ?: Bitmap.createScaledBitmap(cur, dstW, dstH, true)
    }

    private class Taps(val start: IntArray, val count: IntArray, val stride: Int, val w: IntArray)

    /**
     * 一次把"缩到目标尺寸 + 转正"做完，给局部补丁用。
     *
     * 老顺序是 `transform(rawCrop)` 把整块（DJI 这块 16.9M 像素）先转正、再 `resample` 到
     * 7.2M：多一次 61MB 大位图分配、多读一遍全图，实测转正 220ms + 重采样 442ms。
     * 90°/270° 的旋转和轴对齐缩放是可交换的，所以先缩后转结果一样，只用读一遍源像素。
     *
     * 缩小比例不足一半时仍走 [resample]（面积平均 = 理想低通）：BitmapRegionDecoder 已经
     * 按 2 的幂点采过，剩下的零头一般在 0.6~0.95，交给 Skia 的双线性足够，且快一个量级。
     */
    private fun resampleOrient(src: Bitmap, o: Int, dstW: Int, dstH: Int): Bitmap? {
        val swap = o >= 5
        // 90°/270° 时容器方向的宽高和正立方向是反的
        val rawW = if (swap) dstH else dstW
        val rawH = if (swap) dstW else dstH
        if (rawW <= 0 || rawH <= 0 || src.width <= 0 || src.height <= 0) return null
        val ratio = min(rawW.toFloat() / src.width, rawH.toFloat() / src.height)
        val scaled = when {
            src.width == rawW && src.height == rawH -> src
            ratio >= 0.5f -> runCatching {
                Bitmap.createScaledBitmap(src, rawW, rawH, true)
            }.getOrNull()
            else -> resample(src, rawW, rawH)
        } ?: return null
        if (o == 1) return scaled
        val up = transform(scaled, o)
        if (up !== scaled) scaled.recycle()
        return up
    }

    /** 重采样是纯 CPU 活，按行切给几个线程，5M 像素的补丁才不至于卡到下一次手势 */
    private val pool by lazy {
        java.util.concurrent.Executors.newFixedThreadPool(
            (Runtime.getRuntime().availableProcessors() / 2).coerceIn(2, 4)
        )
    }

    private fun runBands(total: Int, block: (Int) -> Unit) =
        runBandsRange(total) { from, to -> for (i in from until to) block(i) }

    private fun runBandsRange(total: Int, block: (Int, Int) -> Unit) {
        val n = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(2, 4)
        if (total < 256 || n <= 1) {
            block(0, total)
            return
        }
        val step = (total + n - 1) / n
        val jobs = ArrayList<java.util.concurrent.Future<*>>(n)
        var a = 0
        while (a < total) {
            val from = a
            val to = minOf(total, a + step)
            jobs.add(pool.submit { block(from, to) })
            a = to
        }
        var err: Throwable? = null
        for (j in jobs) {
            try {
                j.get()
            } catch (e: Throwable) {
                if (err == null) err = e
            }
        }
        err?.let { throw it }
    }

    /** 分离式重采样：area=true 走面积平均（缩小），否则双三次（放大） */
    private fun filter(s: Bitmap, dw: Int, dh: Int, area: Boolean): Bitmap? {
        val sw = s.width
        val sh = s.height
        if (sw <= 0 || sh <= 0 || dw <= 0 || dh <= 0) return null
        val tx = if (area) areaTaps(sw, dw) else cubicTaps(sw, dw)
        // 一次只拷一行（14KB），不再把整块 61MB 拷到 IntArray 里 —— 峰值内存直接少一大半
        val tmp = IntArray(dw * sh)
        runBandsRange(sh) { from, to ->
            val px = IntArray(sw)
            for (y in from until to) {
                s.getPixels(px, 0, sw, 0, y, sw, 1)
                val oo = y * dw
                for (x in 0 until dw) {
                    val st = tx.start[x]
                    val n = tx.count[x]
                    val wb = x * tx.stride
                    var r = 0; var g = 0; var b = 0
                    var j = 0
                    while (j < n) {
                        val wgt = tx.w[wb + j]
                        val c = px[st + j]
                        r += ((c shr 16) and 0xFF) * wgt
                        g += ((c shr 8) and 0xFF) * wgt
                        b += (c and 0xFF) * wgt
                        j++
                    }
                    tmp[oo + x] = (0xFF shl 24) or (sh(r) shl 16) or (sh(g) shl 8) or sh(b)
                }
            }
        }

        val ty = if (area) areaTaps(sh, dh) else cubicTaps(sh, dh)
        val out = IntArray(dw * dh)
        runBands(dh) { y ->
            val st = ty.start[y]
            val n = ty.count[y]
            val wb = y * ty.stride
            val oo = y * dw
            for (x in 0 until dw) {
                var r = 0; var g = 0; var b = 0
                var j = 0
                while (j < n) {
                    val wgt = ty.w[wb + j]
                    val c = tmp[(st + j) * dw + x]
                    r += ((c shr 16) and 0xFF) * wgt
                    g += ((c shr 8) and 0xFF) * wgt
                    b += (c and 0xFF) * wgt
                    j++
                }
                out[oo + x] = (0xFF shl 24) or (sh(r) shl 16) or (sh(g) shl 8) or sh(b)
            }
        }
        // 输出按源色彩空间打标：补丁必须和底图同一个色域，否则拖动时颜色会跳
        val bm = Bitmap.createBitmap(dw, dh, Bitmap.Config.ARGB_8888, true,
            s.colorSpace ?: ColorSpace.get(ColorSpace.Named.SRGB))
        bm.setPixels(out, 0, dw, 0, 0, dw, dh)
        return bm
    }

    /** 定点累加还原成 0..255（权重表按 1/1024 归一） */
    private fun sh(v: Int): Int {
        val x = (v + 512) shr 10
        return if (x < 0) 0 else if (x > 255) 255 else x
    }

    /** 面积平均：每个输出格子覆盖到的源像素按重叠比例加权（缩小专用，质量即理想低通） */
    private fun areaTaps(srcN: Int, dstN: Int): Taps {
        val sc = srcN.toFloat() / dstN
        val stride = kotlin.math.ceil(sc).toInt() + 2
        val start = IntArray(dstN)
        val count = IntArray(dstN)
        val w = IntArray(dstN * stride)
        for (i in 0 until dstN) {
            val a = i * sc
            val b = a + sc
            var lo = kotlin.math.floor(a).toInt()
            var hi = kotlin.math.ceil(b).toInt() - 1
            if (lo < 0) lo = 0
            if (hi > srcN - 1) hi = srcN - 1
            if (hi < lo) hi = lo
            var sum = 0
            var k = 0
            var j = lo
            while (j <= hi) {
                val ov = minOf(b, j + 1f) - maxOf(a, j.toFloat())
                val wi = if (ov > 0f) ((ov / sc) * 1024f + 0.5f).toInt() else 0
                w[i * stride + k] = wi
                sum += wi
                k++
                j++
            }
            if (sum != 1024 && sum > 0) {
                // 归一化补齐舍入误差，保证亮度不漂
                w[i * stride] += 1024 - sum
            }
            start[i] = lo
            count[i] = k
        }
        return Taps(start, count, stride, w)
    }

    /** 每个输出位置的起点、抽头数，以及按输出位序铺开的归一化权重 */
    private fun cubicTaps(srcN: Int, dstN: Int): Taps {
        val sc = srcN.toFloat() / dstN
        val support = if (sc < 1f) 2f else 2f * sc
        val stride = 2 * kotlin.math.ceil(support).toInt() + 3
        val start = IntArray(dstN)
        val count = IntArray(dstN)
        val w = IntArray(dstN * stride)
        for (i in 0 until dstN) {
            val center = (i + 0.5f) * sc - 0.5f
            var lo = kotlin.math.floor(center - support).toInt()
            var hi = kotlin.math.ceil(center + support).toInt()
            if (lo < 0) lo = 0
            if (hi > srcN - 1) hi = srcN - 1
            var sum = 0f
            var k = 0
            var j = lo
            while (j <= hi) {
                val t = (j - center) / (if (sc < 1f) 1f else sc)
                val v = catmull(t)
                w[i * stride + k] = (v * 1024f).toInt()
                sum += v
                k++
                j++
            }
            if (k == 0) {
                w[i * stride] = 1024
                k = 1
            } else {
                var tot = 0
                var q = 0
                while (q < k) { tot += w[i * stride + q]; q++ }
                if (tot != 1024 && tot != 0) w[i * stride] += 1024 - tot
            }
            start[i] = lo
            count[i] = k
        }
        return Taps(start, count, stride, w)
    }

    private fun catmull(t: Float): Float {
        val x = kotlin.math.abs(t)
        return when {
            x < 1f -> 1.5f * x * x * x - 2.5f * x * x + 1f
            x < 2f -> -0.5f * x * x * x + 2.5f * x * x - 4f * x + 2f
            else -> 0f
        }
    }


    /** 把容器方向的一块转成正立方向 */
    private fun transform(src: Bitmap, o: Int): Bitmap {
        val m = Matrix()
        when (o) {
            2 -> m.setScale(-1f, 1f)
            3 -> m.setRotate(180f)
            4 -> m.setScale(1f, -1f)
            5 -> { m.setRotate(90f); m.postScale(-1f, 1f) }
            6 -> m.setRotate(90f)
            7 -> { m.setRotate(-90f); m.postScale(-1f, 1f) }
            8 -> m.setRotate(-90f)
        }
        return runCatching {
            Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true)
        }.getOrDefault(src)
    }
}
