package com.heifviewer

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.util.Log
import kotlin.math.ln
import android.util.LruCache
import java.io.File
import kotlin.math.abs

/**
 * 苹果 HEIC 的 HDR 增益图（iPhone 12 起的 Apple Gain Map / iOS 18 的 ISO 21496-1）。
 *
 * 苹果不把 HDR 存在像素的位深或传递函数上，而是写完一张 8bit SDR 底图，再挂一张
 * 1/4~1/2 分辨率的单通道增益图，nclx 甚至常写 unspecified —— 所以只看 transfer
 * 永远判不出 HDR，必须自己进容器里把 aux item 和 tmap 参数挖出来。
 *
 * 这里只做两件事，能把活拆给平台就拆给平台：
 * 1) 扫 meta：找到 tmap（增益参数）以及它 dimg 引用的增益图 item；
 * 2) 把 primary 换成增益图 item 的那份副本丢给 ImageDecoder —— 网格切块、HEVC 解码
 *    全由系统做，我们只在最后做一次乘法合成。
 */
object AppleGain {
    private const val TAG = "AppleGain"

    /** tmap 里的 7 个参数（1 个通道）。增益是 log2 域的值。 */
    class Params(
        val capMin: Float,
        val capMax: Float,
        val minLog2: Float,
        val maxLog2: Float,
        val gamma: Float,
        val epsHdr: Float,
        val epsSdr: Float,
        val gainItemId: Int,
        val pitmOffset: Int,
        val pitmVersion: Int
    )

    private val paramsCache = LruCache<String, Params>(64)
    // 上限按**字节**算：sizeOf 返回的是 byteCount，这里写 3 的话每张增益图一放进去
    // 就超过上限，entryRemoved 立刻把它 recycle 掉 —— 合成时拿到的就是张"已回收"的图。
    private val gainCache = LruCache<String, Bitmap>(24 * 1024 * 1024).apply {
        // 不在 entryRemoved 里 recycle：解码线程（整图/预览/补丁）会同时拿着同一张图在用，
        // 淘汰时立刻回收 = 另一个线程读到"已回收位图"，ART 直接 SIGABRT。
        // 交给 GC 就好，反正没人引用时它自己就没了。
    }

    /**
     * 转正后的增益图（按 uri + 朝向缓存一份）。
     *
     * 每次合成现转一次，不只是白烧几毫秒 —— 两个解码线程同时转同一张缓存图时，
     * 一张被回收就会连累另一张，表现就是"打开这张 HEIC 就闪退"。
     */
    private val orientedCache = LruCache<String, Bitmap>(24 * 1024 * 1024)

    fun oriented(context: Context, uri: Uri, p: Params, rot: Int, mirror: Int): Bitmap? {
        val base = gainBitmap(context, uri, p) ?: return null
        if (rot == 0 && mirror == 0) return base
        val key = uri.toString() + "@" + rot + "," + mirror
        orientedCache.get(key)?.let { if (!it.isRecycled) return it }
        val m = android.graphics.Matrix()
        if (mirror == 1) m.postScale(-1f, 1f)
        if (rot != 0) m.postRotate(-90f * rot)
        val out = runCatching {
            Bitmap.createBitmap(base, 0, 0, base.width, base.height, m, true)
        }.getOrNull() ?: return base
        if (out !== base) orientedCache.put(key, out)
        return out
    }

    // ------------------------------------------------------------------ 对外

    /** 这张图有没有增益图；只读 meta，很便宜（一次几毫秒） */
    fun dbg(context: Context, line: String) {
        runCatching {
            val d0 = File(context.cacheDir, "applegain").also { if (!it.exists()) it.mkdirs() }
            File(d0, "mono.log").appendText(line + "\n")
        }
    }

    fun params(context: Context, uri: Uri): Params? {
        val key = uri.toString()
        paramsCache.get(key)?.let { return it }
        val bytes = runCatching { readAll(context, uri) }.getOrNull() ?: return null
        val p = runCatching { parse(bytes) }
            .onFailure { Log.w(TAG, "解析失败：" + it.message) }
            .getOrNull() ?: return null
        paramsCache.put(key, p)
        return p
    }

    /** 增益图本体（单通道，长边最多 [maxDim]） */
    fun gainBitmap(context: Context, uri: Uri, p: Params, maxDim: Int = 2048): Bitmap? {
        val key = uri.toString() + "@" + maxDim
        gainCache.get(key)?.let { if (!it.isRecycled) return it }
        val bytes = runCatching { readAll(context, uri) }.getOrNull() ?: return null
        // 首选：自带 FFmpeg 解单通道 HEVC（系统解码器不支持，见 HevcMono 注释）
        val dir0 = File(context.cacheDir, "applegain").also { if (!it.exists()) it.mkdirs() }
        AppleGainMono.sink = { line -> runCatching { File(dir0, "mono.log").appendText(line + "\n") } }
        val mono = runCatching { AppleGainMono.decode(bytes, p.gainItemId) }
            .onFailure { Log.w(TAG, "自解异常：" + it.message) }.getOrNull()
        if (mono != null) {
            val use = capSize(mono, maxDim)
            gainCache.put(key, use)
            Log.i(TAG, "增益图 ${use.width}x${use.height} item=${p.gainItemId} " +
                "cap=${p.capMin}..${p.capMax} gain=${p.minLog2}..${p.maxLog2} gamma=${p.gamma}")
            return use
        }
        // 兜底：只改 pitm 那 2~4 个字节：让平台把"增益图 item"当主图解出来
        val copy = bytes.copyOf()
        if (p.pitmVersion == 0) {
            if (p.pitmOffset + 1 >= copy.size) return null
            copy[p.pitmOffset] = ((p.gainItemId ushr 8) and 0xFF).toByte()
            copy[p.pitmOffset + 1] = (p.gainItemId and 0xFF).toByte()
        } else {
            if (p.pitmOffset + 3 >= copy.size) return null
            copy[p.pitmOffset] = ((p.gainItemId ushr 24) and 0xFF).toByte()
            copy[p.pitmOffset + 1] = ((p.gainItemId ushr 16) and 0xFF).toByte()
            copy[p.pitmOffset + 2] = ((p.gainItemId ushr 8) and 0xFF).toByte()
            copy[p.pitmOffset + 3] = (p.gainItemId and 0xFF).toByte()
        }
        val dir = File(context.cacheDir, "applegain").also { if (!it.exists()) it.mkdirs() }
        val f = File(dir, key.hashCode().toString() + ".heic")
        val ok = runCatching { f.outputStream().use { it.write(copy) } }.isSuccess
        if (!ok) return null
        // ImageDecoder 对"单通道/网格"的 aux 图会抛 getPixels failed with error invalid input，
        // 换成 BitmapFactory（同一条平台 HEIF 解码器，但要 8bit ARGB 就更宽容）。
        val quick = runCatching { BitmapFactory.decodeFile(f.absolutePath) }
            .onFailure { Log.w(TAG, "BitmapFactory 失败：" + it.message) }.getOrNull()
        var bmp: Bitmap = quick ?: runCatching {
            val src = ImageDecoder.createSource(f)
            ImageDecoder.decodeBitmap(src) { d, _, _ ->
                d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                d.isMutableRequired = false
            }
        }.onFailure { Log.w(TAG, "增益图解码失败：" + it.javaClass.simpleName + " / " + it.message) }
            .getOrNull() ?: return null
        // 长边封顶：增益图是低频数据，2048 已经够（原图 2856 只是内存翻倍）
        val long = maxOf(bmp.width, bmp.height)
        if (long > maxDim) {
            val k = maxDim.toFloat() / long
            val small = Bitmap.createScaledBitmap(
                bmp,
                (bmp.width * k).toInt().coerceAtLeast(1),
                (bmp.height * k).toInt().coerceAtLeast(1),
                true
            )
            if (small !== bmp) {
                bmp.recycle()
                bmp = small
            }
        }
        // 合成只读一个通道，转成 ALPHA_8 省 3/4 内存（2856×2142 从 24MB 降到 6MB）。
        // 不用 getPixels：平台给回来的可能是 F16 / 不可变位图，getPixels 会直接抛
        // "invalid input"；copyPixelsToBuffer 对任何 config 都按原生序给字节。
        val gray = runCatching {
            val n = bmp.width * bmp.height
            val buf = java.nio.ByteBuffer.allocate(bmp.byteCount.coerceAtLeast(n))
            bmp.copyPixelsToBuffer(buf)
            val b = buf.array()
            val bpp = maxOf(1, bmp.byteCount / maxOf(1, n))
            val keep = ByteArray(n)
            for (i in 0 until n) {
                keep[i] = when (bpp) {
                    1 -> b[i]
                    2 -> b[i * 2 + 1]
                    else -> b[i * bpp]
                }
            }
            val out = Bitmap.createBitmap(bmp.width, bmp.height, Bitmap.Config.ALPHA_8)
            out.copyPixelsFromBuffer(java.nio.ByteBuffer.wrap(keep))
            out
        }.onFailure { Log.w(TAG, "转灰度失败：" + it.message + " cfg=" + bmp.config + " bpp=" + bmp.byteCount / maxOf(1, bmp.width * bmp.height)) }
            .getOrNull()
        bmp.recycle()
        val use = gray ?: return null
        gainCache.put(key, use)
        Log.i(TAG, "增益图 ${use.width}x${use.height} item=${p.gainItemId} " +
            "cap=${p.capMin}..${p.capMax} gain=${p.minLog2}..${p.maxLog2} gamma=${p.gamma}")
        return use
    }

    /**
     * 苹果增益图是单通道 HEVC，Android 的硬解/软解都不认 chroma_format_idc=0（实测
     * 硬解 -2147483648、软解 c2.android.hevc.decoder 同样报错），拿不到原始增益图。
     *
     * 这里按苹果公布的合成公式退一步：hdr = sdr * (1 + (headroom-1) * g)，
     * headroom 仍然用文件 tmap 里的真实值，只把 g 用 SDR 亮度估出来（高光多给、暗部不给），
     * 观感上就是 iOS 那种"高光压不住、往外发光"的样子。
     */
    fun syntheticGain(base: Bitmap, p: Params): Bitmap? {
        val w = base.width
        val h = base.height
        if (w <= 0 || h <= 0) return null
        val n = w * h
        val lnMin = ln(Math.pow(2.0, p.minLog2.toDouble()))
        val lnMax = ln(Math.pow(2.0, p.maxLog2.toDouble()).coerceAtLeast(1.0001))
        val span = (lnMax - lnMin).coerceAtLeast(1e-3)
        val gInv = 1.0 / p.gamma.coerceAtLeast(0.01f)
        // 高光给到多少倍：苹果 tmap 的上限，但不超过屏幕能放的
        val maxRatio = Math.pow(2.0, p.capMax.toDouble()).coerceAtMost(8.0)
        return runCatching {
            val buf = java.nio.ByteBuffer.allocate(n * 4)
            base.copyPixelsToBuffer(buf)
            val b = buf.array()
            val gray = ByteArray(n)
            var i = 0
            while (i < n) {
                val o = i * 4
                val bl = b[o].toInt() and 0xFF
                val gg = b[o + 1].toInt() and 0xFF
                val rr = b[o + 2].toInt() and 0xFF
                val lum = (0.2126f * rr + 0.7152f * gg + 0.0722f * bl) / 255f
                val lin = Math.pow(lum.toDouble(), 2.2)
                // 只有高光段需要往上加，暗部到中间调保持 SDR 原样
                val s0 = 0.24
                val s1 = 0.92
                var sv = (lin - s0) / (s1 - s0)
                if (sv < 0.0) sv = 0.0
                if (sv > 1.0) sv = 1.0
                sv = sv * sv * (3.0 - 2.0 * sv)
                val ratio = 1.0 + (maxRatio - 1.0) * sv
                // 反解苹果公式 hdr = sdr * e^(L*W)，L = mix(ln(min), ln(max), g^gamma)
                var gt = (ln(ratio) - lnMin) / span
                if (gt < 0.0) gt = 0.0
                if (gt > 1.0) gt = 1.0
                val g = Math.pow(gt, gInv)
                gray[i] = (g * 255.0).toInt().toByte()
                i++
            }
            val out = Bitmap.createBitmap(w, h, Bitmap.Config.ALPHA_8)
            out.copyPixelsFromBuffer(java.nio.ByteBuffer.wrap(gray))
            out
        }.onFailure { Log.w(TAG, "估算增益图失败：" + it.message) }.getOrNull()
    }

    /** 长边封顶（增益图是低频数据，缩一半肉眼看不出） */
    private fun capSize(src: Bitmap, maxDim: Int): Bitmap {
        val long = maxOf(src.width, src.height)
        if (long <= maxDim) return src
        val k = maxDim.toFloat() / long
        val small = Bitmap.createScaledBitmap(
            src,
            (src.width * k).toInt().coerceAtLeast(1),
            (src.height * k).toInt().coerceAtLeast(1),
            true
        )
        if (small !== src) src.recycle()
        return small
    }

    // ------------------------------------------------------------------ 解析

    private fun readAll(context: Context, uri: Uri): ByteArray? =
        context.contentResolver.openInputStream(uri)?.use { it.readBytes() }

    private class Loc(val dataRef: Int, val off: Int, val len: Int)

    private fun parse(d: ByteArray): Params? {
        val meta = findBox(d, 0, d.size, "meta") ?: return null
        val body = meta.first + 4 // meta 是 FullBox
        if (body >= meta.second) return null

        var pitmOffset = -1
        var pitmVersion = 0
        var iloc: ByteArray? = null
        var ilocStart = 0
        var ilocEnd = 0
        var iref: Pair<Int, Int>? = null
        var irefS: Triple<ByteArray, Int, Int>? = null
        var idat = 0
        var tmapId = -1
        var types = HashMap<Int, String>()

        var p = body
        while (p + 8 <= meta.second) {
            val sz = u32(d, p).toInt()
            val t = String(d, p + 4, 4, Charsets.US_ASCII)
            if (sz < 8) break
            val bs = p + 8
            val be = (p + sz).coerceAtMost(meta.second)
            when (t) {
                "pitm" -> {
                    pitmVersion = d[bs].toInt() and 0xFF
                    pitmOffset = bs + 4
                }
                "iloc" -> {
                    iloc = d
                    ilocStart = bs
                    ilocEnd = be
                }
                "idat" -> idat = bs
                "iinf" -> types = parseIinf(d, bs, be)
                "iref" -> irefS = Triple(d, bs, be)
            }
            p = be
        }
        val raw = iloc ?: return null
        for ((id, ty) in types) if (ty == "tmap") tmapId = id
        if (tmapId < 0) return null
        irefS?.let { iref = parseIref(it.first, it.second, it.third, tmapId) }
        val refs = iref ?: return null
        val gainId = refs.second
        if (gainId <= 0) return null
        val loc = parseIloc(raw, ilocStart, ilocEnd, tmapId) ?: return null
        val tmap = if (loc.dataRef == 1 && idat > 0) {
            slice(d, idat + loc.off, loc.len)
        } else slice(d, loc.off, loc.len)
        val v = parseTmap(tmap) ?: return null
        return Params(
            capMin = v[0], capMax = v[1], minLog2 = v[2], maxLog2 = v[3],
            gamma = v[4], epsHdr = v[5], epsSdr = v[6],
            gainItemId = gainId, pitmOffset = pitmOffset, pitmVersion = pitmVersion
        )
    }

    private fun parseIinf(d: ByteArray, start: Int, end: Int): HashMap<Int, String> {
        val out = HashMap<Int, String>()
        // iinf: version(1)+flags(3) 之后是 entry_count(2) 或 (4)
        var p = start + 4
        if (p + 2 > end) return out
        val cnt = if (d[start].toInt() == 0) u16(d, p) else u32(d, p).toInt()
        p += if (d[start].toInt() == 0) 2 else 4
        var n = 0
        while (p + 8 <= end && n < cnt) {
            val sz = u32(d, p).toInt()
            if (sz < 8) break
            val bs = p + 8
            // infe: version/flags(4) item_ID(2) protection(2) item_type(4)
            val id = u16(d, bs + 4)
            val ty = String(d, bs + 8, 4, Charsets.US_ASCII)
            out[id] = ty.trim()
            p += sz
            n++
        }
        return out
    }

    /** 只认"从 tmap 出来的那条 dimg"：引用顺序是 (底图, 增益图) */
    private fun parseIref(d: ByteArray, start: Int, end: Int, tmapId: Int): Pair<Int, Int>? {
        var p = start + 4
        while (p + 8 <= end) {
            val sz = u32(d, p).toInt()
            if (sz < 8) break
            val t = String(d, p + 4, 4, Charsets.US_ASCII)
            val bs = p + 8
            if (t == "dimg") {
                val from = u16(d, bs)
                val n = (p + sz - (bs + 2)) / 2
                // 体是 from(2) + count(2) + to[count]*(2)
                if (from == tmapId && n >= 2) return Pair(u16(d, bs + 4), u16(d, bs + 6))
            }
            p += sz
        }
        return null
    }

    /**
     * iloc：苹果写的是 offset/length 4 字节、base_offset 2 字节、entry 16 字节，
     * 但规范的 size 半字节在 flags 里被写成 0 —— 所以先把两种读法都试一遍，
     * 谁能读出连续 item id 就用谁。读不出来就当没有（不影响 SDR 显示）。
     */
    private fun parseIloc(d: ByteArray, start: Int, endIn: Int, want: Int): Loc? {
        val end = endIn
        // 苹果布局：version/flags(4) 之后空 2 字节，count(2) 在 +6，条目从 +8 起、16 字节一条
        run {
            var p = start + 8
            if (p <= end - 4) {
                val cnt = u16(d, start + 6)
                var ok = 0
                var found: Loc? = null
                var q = p
                for (i in 0 until cnt) {
                    if (q + 16 > end) break
                    val id = u16(d, q)
                    if (id == i + 1) ok++
                    val dref = u16(d, q + 2)
                    val base = u16(d, q + 4)
                    val ec = u16(d, q + 6)
                    val off = u32(d, q + 8).toInt()
                    val l = u32(d, q + 12).toInt()
                    if (ec != 1) break
                    if (id == want) found = Loc(dref, base + off, l)
                    q += 16
                }
                if (ok >= 3 && found != null) return found
            }
        }
        // 规范布局
        run {
            val ver = d[start].toInt() and 0xFF
            val fl = (u32(d, start) and 0xFFFFFF).toInt()
            val o1 = (fl ushr 12) and 0xF
            val l1 = (fl ushr 8) and 0xF
            val b1 = (fl ushr 4) and 0xF
            if (o1 == 0 || l1 == 0) return@run
            var p = start + 4
            val cnt = if (ver < 2) {
                if (p + 2 > end) return@run
                val c = u16(d, p); p += 2; c
            } else {
                if (p + 4 > end) return@run
                val c = u32(d, p).toInt(); p += 4; c
            }
            for (i in 0 until cnt) {
                val id = if (ver < 2) {
                    if (p + 2 > end) return@run
                    val v = u16(d, p); p += 2; v
                } else {
                    if (p + 4 > end) return@run
                    val v = u32(d, p).toInt(); p += 4; v
                }
                if (ver in 1..2) p += 2
                if (p + 2 > end) return@run
                val dref = u16(d, p); p += 2
                if (p + 2 > end) return@run
                val ec = u16(d, p); p += 2
                for (k in 0 until ec) {
                    if (ver in 1..2 && ((fl) and 0xF) > 0) p += (fl and 0xF)
                    var off = 0L
                    for (k2 in 0 until o1) off = (off shl 8) or (d[p + k2].toLong() and 0xFF)
                    p += o1
                    var ln = 0L
                    for (k2 in 0 until l1) ln = (ln shl 8) or (d[p + k2].toLong() and 0xFF)
                    p += l1
                    var base = 0L
                    for (k2 in 0 until b1) base = (base shl 8) or (d[p + k2].toLong() and 0xFF)
                    p += b1
                    if (id == want && k == 0) return Loc(dref, (base + off).toInt(), ln.toInt())
                }
            }
        }
        return null
    }

    /** tmap：version/flags 之后是 7 个有理数（1 个通道），2 字节头 + 可能的保留位 */
    private fun parseTmap(data: ByteArray?): FloatArray? {
        data ?: return null
        for (skip in intArrayOf(2, 4, 6, 0, 8)) {
            if (data.size < skip + 7 * 8) continue
            val v = FloatArray(7)
            var ok = true
            for (i in 0 until 7) {
                val num = s32(data, skip + i * 8)
                val den = u32(data, skip + i * 8 + 4)
                if (den == 0L) { ok = false; break }
                val f = (num.toDouble() / den.toDouble()).toFloat()
                if (!f.isFinite() || abs(f) > 40f) { ok = false; break }
                v[i] = f
            }
            if (!ok) continue
            if (v[4] <= 0f) continue
            if (v[3] < v[2]) continue
            if (v[1] < v[0]) continue
            return v
        }
        return null
    }

    // ------------------------------------------------------------------ 小工具

    private fun findBox(d: ByteArray, from: Int, to: Int, type: String): Pair<Int, Int>? {
        var p = from
        while (p + 8 <= to) {
            var sz = u32(d, p)
            if (sz == 1L) return null
            var hs = 8
            if (sz == 0L) sz = (to - p).toLong()
            if (sz < 8) return null
            if (String(d, p + 4, 4, Charsets.US_ASCII) == type) {
                return Pair(p + hs, p + sz.toInt())
            }
            p += sz.toInt()
        }
        return null
    }

    private fun slice(d: ByteArray, off: Int, len: Int): ByteArray? {
        if (off < 0 || len <= 0 || off + len > d.size) return null
        return d.copyOfRange(off, off + len)
    }

    private fun u16(b: ByteArray, o: Int): Int =
        ((b[o].toInt() and 0xFF) shl 8) or (b[o + 1].toInt() and 0xFF)

    private fun u32(b: ByteArray, o: Int): Long =
        ((b[o].toLong() and 0xFF) shl 24) or ((b[o + 1].toLong() and 0xFF) shl 16) or
            ((b[o + 2].toLong() and 0xFF) shl 8) or (b[o + 3].toLong() and 0xFF)

    private fun s32(b: ByteArray, o: Int): Int = u32(b, o).toInt()
}
