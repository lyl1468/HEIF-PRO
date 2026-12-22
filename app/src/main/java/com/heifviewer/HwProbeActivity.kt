package com.heifviewer

import android.app.Activity
import android.media.MediaCodec
import android.media.MediaFormat
import android.net.Uri
import android.os.Bundle
import android.util.Log
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

/**
 * 临时探针：只回答一个问题 —— 这颗 SoC 的 HEVC 硬件解码器吃不吃 Main 4:2:2 10bit。
 *
 * 做法：把容器里的 hvcC 当 csd-0、把一块图块的裸流当一帧喂给 MediaCodec，
 * 看 configure 是否成功、输出帧的 color format / 尺寸 / 亮度分布是否正确、耗时多少。
 * 结论只打到 logcat（tag = HwProbe），不画界面。
 *
 * 喂法有两种：原样（长度前缀 NAL）和改写成 Annex-B（00 00 00 01 起始码），哪个能出画就用哪个。
 * 验证完这个类应当删除。
 */
class HwProbeActivity : Activity() {

    private val tag = "HwProbe"

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val uriStr = intent.getStringExtra("uri")
        val uri = if (uriStr != null) Uri.parse(uriStr)
        else Uri.fromFile(java.io.File(filesDir, "test.HEIF"))
        mode = intent.getStringExtra("mode")
        Thread { run(uri) }.start()
    }

    private var mode: String? = null

    private fun run(uri: Uri) {
        val t0 = System.currentTimeMillis()
        try {
            val pfd = contentResolver.openFileDescriptor(uri, "r")
            if (pfd == null) {
                Log.e(tag, "打不开 $uri")
                return
            }
            pfd.use { fd ->
                val info = HeifNative.gridInfo(fd.fd)
                if (info == null) {
                    Log.e(tag, "gridInfo 失败：${HeifNative.lastError()}")
                    return
                }
                Log.i(tag, "容器：${info[0]}x${info[1]} 网格 ${info[2]}列×${info[3]}行 " +
                        "图块 ${info[4]}x${info[5]} 共 ${info[6]} 块")

                val tProbe = System.currentTimeMillis()
                HeifNative.probe(fd.fd)
                Log.i(tag, "容器解析（与解码同一条 load 路径）${System.currentTimeMillis() - tProbe}ms")

                val hvcc = HeifNative.hvccBytes(fd.fd)
                if (hvcc == null) {
                    Log.e(tag, "取 hvcC 失败：${HeifNative.lastError()}")
                    return
                }
                Log.i(tag, "hvcC ${hvcc.size}B 首字节=0x${hex(hvcc, 0, 4)} " +
                        "profile_idc=${hvcc[1].toInt() and 0x1F} " +
                        "chroma=${hvcc[16].toInt() and 0x03} " +
                        "bitDepth=${8 + (hvcc[17].toInt() and 0x07)}/" +
                        "${8 + (hvcc[18].toInt() and 0x07)}")

                val tiles = ArrayList<ByteArray>()
                for (i in 0 until info[6]) {
                    val t = HeifNative.tileBytes(fd.fd, i) ?: break
                    tiles.add(t)
                }
                if (tiles.isEmpty()) {
                    Log.e(tag, "取图块失败：${HeifNative.lastError()}")
                    return
                }
                val head = tiles[0]
                Log.i(tag, "第0块 ${head.size}B 头 16B=0x${hex(head, 0, 16)}")

                if (mode == "cpu") {
                    benchCpu(fd.fd, info)
                    return@use
                }
                if (mode == "threads") {
                    benchThreads(fd.fd, info)
                    return@use
                }
                if (mode == "par") {
                    benchPar(fd.fd, info)
                    return@use
                }

                benchCpu(fd.fd, info)

                val ok = tryDecode(hvcc, tiles, info[4], info[5], "原样")
                        || tryDecode(annexB(head), listOf(annexB(head)) + tiles.drop(1).map { annexB(it) },
                                info[4], info[5], "Annex-B")
                Log.i(tag, if (ok) "结论：硬件可解" else "结论：硬件不可解")
            }

            listHevcCodecs()
            timePlatformDecoder(uri)
        } catch (t: Throwable) {
            Log.e(tag, "异常：${t.javaClass.simpleName} ${t.message}")
        } finally {
            Log.i(tag, "探针结束，总耗时 ${System.currentTimeMillis() - t0}ms")
            runOnUiThread { finish() }
        }
    }

    /** 4 字节长度前缀 → Annex-B 起始码；不是这种格式就原样返回。 */
    private fun annexB(data: ByteArray): ByteArray {
        if (data.size < 8) return data
        val first = ((data[0].toInt() and 0xFF) shl 24) or ((data[1].toInt() and 0xFF) shl 16) or
                ((data[2].toInt() and 0xFF) shl 8) or (data[3].toInt() and 0xFF)
        if (first == 1) return data   // 已经是起始码
        var pos = 0
        val out = ByteArrayOutputStream(data.size + 64)
        while (pos + 4 <= data.size) {
            val len = ((data[pos].toInt() and 0xFF) shl 24) or ((data[pos + 1].toInt() and 0xFF) shl 16) or
                    ((data[pos + 2].toInt() and 0xFF) shl 8) or (data[pos + 3].toInt() and 0xFF)
            if (len <= 0 || pos + 4 + len > data.size) {
                Log.w(tag, "长度前缀解析失败 pos=$pos len=$len")
                return data
            }
            out.write(byteArrayOf(0, 0, 0, 1))
            out.write(data, pos + 4, len)
            pos += 4 + len
        }
        if (pos != data.size) return data
        val converted = out.toByteArray()
        Log.i(tag, "改写为 Annex-B：${data.size}B → ${converted.size}B")
        return converted
    }

    private fun tryDecode(hvcc: ByteArray, tiles: List<ByteArray>, w: Int, h: Int,
                          label: String): Boolean {
        Log.i(tag, "—— 尝试 $label 喂法")
        var codec: MediaCodec? = null
        try {
            codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_HEVC)
            val fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_HEVC, w, h)
            fmt.setByteBuffer("csd-0", ByteBuffer.wrap(hvcc))
            codec.configure(fmt, null, null, 0)
            codec.start()
            Log.i(tag, "  configure 成功（${codec.name}）")

            val bufInfo = MediaCodec.BufferInfo()
            feed(codec, tiles[0])
            val ms = pump(codec, bufInfo, 3_000, tiles.size == 1)
            if (ms < 0) {
                Log.w(tag, "  $label 没出画")
                return false
            }
            Log.i(tag, "  ✅ $label 出画：${ms}ms，${bufInfo.size}B flags=0x" +
                    "${Integer.toHexString(bufInfo.flags)}")
            dumpFrame(codec, outIdx, bufInfo)
            codec.releaseOutputBuffer(outIdx, false)

            // 稳态耗时
            var total = 0L
            var n = 0
            for (i in 1 until tiles.size) {
                feed(codec, tiles[i])
                val t = pump(codec, bufInfo, 3_000, false)
                if (t < 0) break
                codec.releaseOutputBuffer(outIdx, false)
                total += t
                n++
                Log.i(tag, "  第 $i 块 $t ms")
            }
            if (n > 0) Log.i(tag, "  稳态 $n 块平均 ${total / n}ms/块")
            return true
        } catch (t: Throwable) {
            Log.e(tag, "  ❌ $label 失败：${t.javaClass.simpleName} ${t.message}")
            return false
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
        }
    }

    private var outIdx = -1

    private fun feed(codec: MediaCodec, data: ByteArray) {
        var tries = 0
        while (tries++ < 20) {
            val idx = codec.dequeueInputBuffer(10_000)
            if (idx < 0) continue
            val buf = codec.getInputBuffer(idx)!!
            buf.clear()
            buf.put(data)
            codec.queueInputBuffer(idx, 0, data.size, 0, 0)
            return
        }
        throw IllegalStateException("输入缓冲一直拿不到")
    }

    /** 等一帧真画面；sendEos=true 时补一个 EOS 让它把最后一帧吐出来。返回耗时。 */
    private fun pump(codec: MediaCodec, bufInfo: MediaCodec.BufferInfo, timeoutMs: Int,
                     sendEos: Boolean): Long {
        outIdx = -1
        val t0 = System.currentTimeMillis()
        var eosSent = false
        while (System.currentTimeMillis() - t0 < timeoutMs) {
            if (sendEos && !eosSent) {
                val idx = codec.dequeueInputBuffer(0)
                if (idx >= 0) {
                    codec.queueInputBuffer(idx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    eosSent = true
                }
            }
            val idx = codec.dequeueOutputBuffer(bufInfo, 10_000)
            when {
                idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val of = codec.outputFormat
                    val cf = of.getInteger(MediaFormat.KEY_COLOR_FORMAT)
                    Log.i(tag, "  输出格式 ${of.getInteger(MediaFormat.KEY_WIDTH)}x" +
                            "${of.getInteger(MediaFormat.KEY_HEIGHT)} color=$cf(${colorName(cf)}) " +
                            "stride=${runCatching { of.getInteger(MediaFormat.KEY_STRIDE) }.getOrNull()}")
                }
                idx >= 0 -> {
                    if ((bufInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0 ||
                            bufInfo.size <= 0) {
                        codec.releaseOutputBuffer(idx, false)
                        if ((bufInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            Log.w(tag, "  收到 EOS，没有更多画面")
                        }
                    } else {
                        outIdx = idx
                        return System.currentTimeMillis() - t0
                    }
                }
            }
        }
        return -1
    }

    /** 把硬件输出帧的亮度平面落成一张 PNG，用来肉眼确认解的是不是正确画面。 */
    private fun dumpFrame(codec: MediaCodec, idx: Int, bufInfo: MediaCodec.BufferInfo) {
        val image = codec.getOutputImage(idx)
        if (image == null) {
            Log.w(tag, "  getOutputImage 返回 null")
            return
        }
        val iw = image.width
        val ih = image.height
        Log.i(tag, "  Image ${iw}x${ih} format=${image.format} planes=${image.planes.size}")
        for ((i, p) in image.planes.withIndex()) {
            Log.i(tag, "    plane$i rowStride=${p.rowStride} pixelStride=${p.pixelStride} " +
                    "buf=${p.buffer.remaining()}")
        }
        val y = image.planes[0]
        val buf = y.buffer
        val wide = buf.remaining() >= iw * ih * 2
        val pixels = IntArray(iw * ih)
        var sum = 0.0
        var minL = 255
        var maxL = 0
        for (row in 0 until ih) {
            for (col in 0 until iw) {
                val off = row * y.rowStride + col * y.pixelStride
                val v = if (wide) {
                    if (off + 1 < buf.limit())
                        (((buf.get(off).toInt() and 0xFF) or
                                ((buf.get(off + 1).toInt() and 0xFF) shl 8)) ushr 2) and 0xFF
                    else 0
                } else {
                    if (off < buf.limit()) buf.get(off).toInt() and 0xFF else 0
                }
                sum += v
                if (v < minL) minL = v
                if (v > maxL) maxL = v
                pixels[row * iw + col] = (0xFF shl 24) or (v shl 16) or (v shl 8) or v
            }
        }
        Log.i(tag, "  亮度 min=$minL max=$maxL mean=${"%.1f".format(sum / pixels.size)} " +
                "(${if (wide) "16bit 字" else "8bit"})")
        val bmp = android.graphics.Bitmap.createBitmap(pixels, iw, ih,
                android.graphics.Bitmap.Config.ARGB_8888)
        val f = java.io.File(filesDir, "hw_probe.png")
        java.io.FileOutputStream(f).use {
            bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
        }
        Log.i(tag, "  已写 ${f.absolutePath}（${f.length()}B）")
    }

    /** 整图 6 块，按不同 worker 数各跑一遍：验证块级并行到底提速多少。 */
    private fun benchPar(fd: Int, info: IntArray) {
        Log.i(tag, "—— 块级并行：整图 6 块 × 不同 worker 数")
        // 半分辨率目标位图，只为量解码吞吐，不追求 1:1
        val bmp = android.graphics.Bitmap.createBitmap(info[0] / 2, info[1] / 2,
                android.graphics.Bitmap.Config.ARGB_8888)
        for (w in intArrayOf(1, 2, 3, 6)) {
            val t0 = System.currentTimeMillis()
            val r = HeifNative.decodeRegion(fd, bmp, 0, 0, info[0], info[1],
                    false, 2.0f, null, w, false)
            Log.i(tag, "  workers=$w 整图 ${System.currentTimeMillis() - t0}ms ret=$r")
        }
        bmp.recycle()
    }

    /** 线程数 × 单块解码耗时的曲线：判断切片多线程到底有没有吃到多核。 */
    private fun benchThreads(fd: Int, info: IntArray) {
        Log.i(tag, "—— 线程数扫一遍（块 0 和块 3，各解一次）")
        val tw = info[4]
        val th = info[5]
        val cols = info[2]
        val bmp = android.graphics.Bitmap.createBitmap(tw, th,
                android.graphics.Bitmap.Config.ARGB_8888)
        val targets = intArrayOf(0, 3)
        for (n in intArrayOf(0, 1, 2, 4, 8)) {
            HeifNative.setDecodeThreads(n)
            for (i in targets) {
                val col = i % cols
                val row = i / cols
                val t0 = System.currentTimeMillis()
                HeifNative.decodeRegion(fd, bmp, col * tw, row * th, tw, th, false, 2.0f, null, 1, false)
                Log.i(tag, "  线程=${if (n == 0) "自动" else n} 块$i ${System.currentTimeMillis() - t0}ms")
            }
        }
        HeifNative.setDecodeThreads(0)
        bmp.recycle()
    }

    /** 现有软解路径的分块耗时基准：按 1:1 逐块解，量每块多少毫秒。 */
    private fun benchCpu(fd: Int, info: IntArray) {
        Log.i(tag, "—— 软解基准（每块 1:1 解一次）")
        val tw = info[4]
        val th = info[5]
        val cols = info[2]
        val bmp = android.graphics.Bitmap.createBitmap(tw, th,
                android.graphics.Bitmap.Config.ARGB_8888)
        for (pass in 0 until 2) {
            var total = 0L
            for (i in 0 until info[6]) {
                val col = i % cols
                val row = i / cols
                val t0 = System.currentTimeMillis()
                val r = HeifNative.decodeRegion(fd, bmp, col * tw, row * th, tw, th,
                        false, 2.0f, null, 1, false)
                val ms = System.currentTimeMillis() - t0
                total += ms
                Log.i(tag, "  第${pass}遍 块$i ($col,$row) ${ms}ms ret=$r")
            }
            Log.i(tag, "  第${pass}遍 整图 ${total}ms，平均 ${total / info[6]}ms/块")
        }
        bmp.recycle()
    }

    /** 平台自报的 HEVC 解码能力：profileLevels 里有没有 4:2:2 10bit。 */
    private fun listHevcCodecs() {
        Log.i(tag, "—— 解码器能力表")
        try {
            val list = android.media.MediaCodecList(android.media.MediaCodecList.ALL_CODECS)
            for (ci in list.codecInfos) {
                if (ci.isEncoder) continue
                if (!ci.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, true) }) continue
                val caps = runCatching {
                    ci.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_HEVC)
                }.getOrNull()
                val pl = caps?.profileLevels ?: continue
                val names = pl.take(40).joinToString(", ") { profileName(it.profile) }
                Log.i(tag, "  ${ci.name} 硬件=${ci.isHardwareAccelerated} profiles: $names")
            }
        } catch (t: Throwable) {
            Log.w(tag, "  枚举失败：${t.message}")
        }
    }

    /** 把 profile 常量翻成名字，靠反射拿，避免记错数值。 */
    private fun profileName(p: Int): String {
        val names = profileConsts[p]
        return if (names != null) "$names($p)" else "？($p)"
    }

    private val profileConsts: Map<Int, String> by lazy {
        val out = HashMap<Int, String>()
        runCatching {
            val clz = Class.forName("android.media.MediaCodecInfo\$CodecProfileLevel")
            for (f in clz.declaredFields) {
                if (!f.name.startsWith("HEVCProfile")) continue
                f.isAccessible = true
                out[f.getInt(null)] = f.name.removePrefix("HEVCProfile")
            }
        }
        out
    }

    /** 用系统自己的 HEIF 解码器解一遍：够快就说明硬件通路能解这种图。 */
    private fun timePlatformDecoder(uri: Uri) {
        Log.i(tag, "—— 系统 ImageDecoder 对照")
        try {
            val t0 = System.currentTimeMillis()
            val src = android.graphics.ImageDecoder.createSource(contentResolver, uri)
            val bmp = android.graphics.ImageDecoder.decodeBitmap(src) { decoder, info, _ ->
                decoder.allocator = android.graphics.ImageDecoder.ALLOCATOR_SOFTWARE
                decoder.isMutableRequired = false
                Log.i(tag, "  源图 ${info.size.width}x${info.size.height} " +
                        "mime=${info.mimeType} isAnimated=${info.isAnimated}")
                decoder.setTargetSize(1680, 1120)
            }
            val ms = System.currentTimeMillis() - t0
            Log.i(tag, "  ImageDecoder 出图 ${bmp.width}x${bmp.height} " +
                    "config=${bmp.config} 耗时 ${ms}ms")
            // 取中心区域亮度均值，确认不是全黑/全白
            var sum = 0.0
            var n = 0
            val stepX = (bmp.width / 100).coerceAtLeast(1)
            val stepY = (bmp.height / 100).coerceAtLeast(1)
            var y = 0
            while (y < bmp.height) {
                var x = 0
                while (x < bmp.width) {
                    val c = bmp.getPixel(x, y)
                    sum += ((c shr 16 and 0xFF) * 0.2126 + (c shr 8 and 0xFF) * 0.7152 +
                            (c and 0xFF) * 0.0722)
                    n++
                    x += stepX
                }
                y += stepY
            }
            Log.i(tag, "  亮度均值 ${"%.1f".format(sum / n)}（0=全黑 255=全白）")
            bmp.recycle()
        } catch (t: Throwable) {
            Log.w(tag, "  系统解码失败：${t.javaClass.simpleName} ${t.message}")
        }
    }

    private fun hex(b: ByteArray, from: Int, n: Int): String {
        val sb = StringBuilder()
        for (i in from until minOf(from + n, b.size)) {
            sb.append("%02x".format(b[i]))
        }
        return sb.toString()
    }

    private fun colorName(cf: Int): String = when (cf) {
        19 -> "YUV420Planar"
        21 -> "YUV420SemiPlanar NV12"
        2135033992 -> "Flexible YUV420"
        0x7F000789 -> "私有"
        0x7F420888 -> "Flexible YUV"
        else -> "未知"
    }
}

