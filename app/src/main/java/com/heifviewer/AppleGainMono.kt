package com.heifviewer

import android.graphics.Bitmap
import android.util.Log
import java.nio.ByteBuffer
import kotlin.math.max
import kotlin.math.min

/**
 * 苹果 HEIC 增益图（单通道 HEVC 小图网格）解析 + 拼接。
 *
 * 这张图在文件里是 3×5 或 5×9 的块，每块一个独立 HEVC 帧，参数集在 hvcC 里。
 * 苹果这份 grid 只记整张尺寸、不记逐块尺寸；块本身是**等尺寸**的（不随整图均分），
 * 整图宽高只是"前 N-1 列整块 + 最后一列裁掉一部分"，所以拼接必须按真实块尺寸逐块贴。
 */
object AppleGainMono {
    private const val TAG = "AppleGain"

    var sink: ((String) -> Unit)? = null
    private fun note(m: String) { sink?.invoke(m) }

    private class Loc(val method: Int, val dataRef: Int, val off: Int, val len: Int)

    fun decode(d: ByteArray, gainItemId: Int): Bitmap? {
        val meta = box(d, 0, d.size, "meta") ?: run { note("无 meta"); return null }
        var ilocS = -1
        var ilocE = -1
        var idat = -1
        var iprpS = -1
        var iprpE = -1
        var irefS = -1
        var irefE = -1
        var p = meta.first + 4
        while (p + 8 <= meta.second) {
            val sz = u32(d, p)
            if (sz < 8) break
            val t = String(d, p + 4, 4, Charsets.US_ASCII)
            val bs = p + 8
            val be = (p + sz).coerceAtMost(meta.second)
            when (t) {
                "iloc" -> { ilocS = bs; ilocE = be }
                "idat" -> idat = bs
                "iprp" -> { iprpS = bs; iprpE = be }
                "iref" -> { irefS = bs; irefE = be }
            }
            p = be
        }
        if (ilocS < 0 || iprpS < 0 || idat < 0) {
            note("缺 box iloc=$ilocS iprp=$iprpS idat=$idat")
            return null
        }

        val iloc = parseIlocAll(d, ilocS, ilocE) ?: run { note("iloc 解析失败"); return null }
        val tiles = dimgOf(d, irefS, irefE, gainItemId) ?: run { note("无 dimg refs"); return null }
        val gl = iloc[gainItemId] ?: run { note("缺 grid item"); return null }
        val gb = dataOf(d, idat, gl) ?: run { note("grid 数据缺失"); return null }

        // grid: version(1) flags(1) rows-1(1) cols-1(1) [整张 (w<<16|h)]
        val flags = gb[1].toInt() and 0xFF
        val rows = (gb[2].toInt() and 0xFF) + 1
        val cols = (gb[3].toInt() and 0xFF) + 1
        var gi = 4
        var outW = 0
        var outH = 0
        if (flags and 1 != 0) {
            outW = s32(gb, gi); outH = s32(gb, gi + 4); gi += 8
        } else if (gb.size - gi >= 4) {
            val v = s32(gb, gi)
            outW = (v ushr 16) and 0xFFFF
            outH = v and 0xFFFF
        }
        if (outW <= 0 || outH <= 0) { note("grid 尺寸异常 $outW x $outH"); return null }
        if (tiles.size < rows * cols) {
            note("块数不符 tiles=${tiles.size} ${rows}x$cols")
            return null
        }

        val csd = hvcCFor(d, iprpS, iprpE, tiles[0]) ?: run { note("找不到 hvcC"); return null }
        val prefix = paramSets(csd)
        note("参数集=" + (prefix?.size ?: -1) + " 块数=" + tiles.size + " " + rows + "x" + cols)

        val gray = ByteArray(outW * outH)
        val st = System.currentTimeMillis()
        var ok = 0
        // 关键：HEIF 的 grid 里每块是**等尺寸**的（这里是 640×896），整图 2856×2142
        // 只是"前 4 列整块 + 最后一列 296 宽"这样被裁出来 —— 不是把 5 列均分。
        // 以前按 outW/cols=571 把每块 640 压成 571，等于整张增益图向左上收缩 12%，
        // 和底图越往右下错得越多：天空里出现人脸的"重影"、左边一条竖直亮带，就是它。
        // 现在按真实块尺寸逐块贴，边缘多出来的部分直接裁掉。
        var tileW = 0
        var tileH = 0
        for (i in 0 until rows * cols) {
            val l = iloc[tiles[i]] ?: continue
            val src = dataOf(d, idat, l) ?: continue
            val r = i / cols
            val c = i % cols
            val annex = if (prefix != null) prefix + toAnnexB(src) else toAnnexB(src)
            val hintW = if (tileW > 0) tileW else max(1, outW / cols)
            val hintH = if (tileH > 0) tileH else max(1, outH / rows)
            val px = HevcMono.decode(annex, hintW, hintH)
            if (px == null) {
                note("块 $i 失败 annex=${annex.size} hint=${hintW}x$hintH 原因=${HevcMono.lastError}")
                continue
            }
            if (tileW == 0) {
                tileW = px.w
                tileH = px.h
                note("块尺寸 $tileW x $tileH · grid ${cols}x$rows 输出 ${outW}x$outH")
            }
            val tx0 = c * tileW
            val ty0 = r * tileH
            if (tx0 >= outW || ty0 >= outH) continue
            ok++
            val cw = min(tileW, outW - tx0)
            val chh = min(tileH, outH - ty0)
            for (y in 0 until chh) {
                val sy = if (px.h == tileH) y else (y * px.h / tileH).coerceAtMost(px.h - 1)
                var dI = (ty0 + y) * outW + tx0
                val sRow = sy * px.w
                for (x in 0 until cw) {
                    val sx = if (px.w == tileW) x else (x * px.w / tileW).coerceAtMost(px.w - 1)
                    gray[dI + x] = px.data[sRow + sx]
                }
            }
        }
        if (ok == 0) { note("全部块失败"); return null }
        note("增益图自解 ${outW}x$outH 块 $ok/${rows * cols} ${System.currentTimeMillis() - st}ms")
        return runCatching {
            val out = Bitmap.createBitmap(outW, outH, Bitmap.Config.ALPHA_8)
            out.copyPixelsFromBuffer(ByteBuffer.wrap(gray))
            out
        }.onFailure { Log.w(TAG, "灰度写入失败：" + it.message) }.getOrNull()
    }

    // ---------------------------------------------------------------- 解析

    private fun parseIlocAll(d: ByteArray, s: Int, e: Int): HashMap<Int, Loc>? {
        var p = s
        val version = d[p].toInt() and 0xFF
        val s1 = d[p + 4].toInt() and 0xFF
        val s2 = d[p + 5].toInt() and 0xFF
        val offSize = s1 ushr 4
        val lenSize = s1 and 0xF
        val baseSize = s2 ushr 4
        val idxSize = if (version >= 1) s2 and 0xF else 0
        p += 6
        val count = if (version < 2) u16(d, p) else s32(d, p)
        p += if (version < 2) 2 else 4
        val out = HashMap<Int, Loc>()
        for (i in 0 until count) {
            val id = if (version < 2) { val v = u16(d, p); p += 2; v } else { val v = s32(d, p); p += 4; v }
            val method = u16(d, p) and 0xF
            p += 2
            val dataRef = u16(d, p); p += 2
            val base = readN(d, p, baseSize); p += baseSize
            val nExt = u16(d, p); p += 2
            for (k in 0 until nExt) {
                if (version >= 1) p += idxSize
                val off = readN(d, p, offSize); p += offSize
                val len = readN(d, p, lenSize); p += lenSize
                if (k == 0) out[id] = Loc(method, dataRef, base + off, len)
            }
        }
        return out
    }

    private fun dimgOf(d: ByteArray, s: Int, e: Int, from: Int): IntArray? {
        if (s < 0) return null
        var p = s + 4 // iref 是 FullBox
        while (p + 8 <= e) {
            val sz = u32(d, p)
            if (sz < 8) break
            val t = String(d, p + 4, 4, Charsets.US_ASCII)
            val bs = p + 8
            val be = (p + sz).coerceAtMost(e)
            if (t == "dimg") {
                var q = bs
                val f = u16(d, q); q += 2
                val n = u16(d, q); q += 2
                val ids = IntArray(n)
                for (i in 0 until n) { ids[i] = u16(d, q); q += 2 }
                if (f == from) return ids
            }
            p = be
        }
        return null
    }

    private fun hvcCFor(d: ByteArray, s: Int, e: Int, item: Int): ByteArray? {
        var ipcoS = -1
        var ipcoE = -1
        var ipmaS = -1
        var ipmaE = -1
        var p = s
        while (p + 8 <= e) {
            val sz = u32(d, p)
            if (sz < 8) break
            val t = String(d, p + 4, 4, Charsets.US_ASCII)
            val bs = p + 8
            val be = (p + sz).coerceAtMost(e)
            if (t == "ipco") { ipcoS = bs; ipcoE = be }
            if (t == "ipma") { ipmaS = bs; ipmaE = be }
            p = be
        }
        if (ipcoS < 0 || ipmaS < 0) return null
        val props = ArrayList<Pair<String, ByteArray?>>()
        var q = ipcoS
        while (q + 8 <= ipcoE) {
            val sz = u32(d, q)
            if (sz < 8) break
            val t = String(d, q + 4, 4, Charsets.US_ASCII)
            val bs = q + 8
            val be = (q + sz).coerceAtMost(ipcoE)
            props.add(t to if (t == "hvcC") slice(d, bs, be - bs) else null)
            q = be
        }
        var r = ipmaS
        val version = d[r].toInt() and 0xFF
        val flags = ((d[r + 1].toInt() and 0xFF) shl 16) or ((d[r + 2].toInt() and 0xFF) shl 8) or
            (d[r + 3].toInt() and 0xFF)
        r += 4
        val n = s32(d, r); r += 4
        for (i in 0 until n) {
            val id = if (version < 1) { val v = u16(d, r); r += 2; v } else { val v = s32(d, r); r += 4; v }
            val ac = d[r].toInt() and 0xFF
            r += 1
            val list = IntArray(ac)
            for (k in 0 until ac) {
                if (flags and 1 != 0) { list[k] = u16(d, r) and 0x7FFF; r += 2 } else { list[k] = d[r].toInt() and 0x7F; r += 1 }
            }
            if (id != item) continue
            for (ix in list) {
                val pair = props.getOrNull(ix - 1) ?: continue
                if (pair.first == "hvcC" && pair.second != null) return pair.second
            }
        }
        return null
    }

    /** hvcC 里的 VPS/SPS/PPS 抽成 Annex-B 前置（每块是独立帧，参数集得自己带） */
    private fun paramSets(hvcc: ByteArray): ByteArray? {
        if (hvcc.size < 23) return null
        var p = 22
        val nArrays = hvcc[p].toInt() and 0xFF
        p++
        val out = java.io.ByteArrayOutputStream()
        for (a in 0 until nArrays) {
            if (p + 3 > hvcc.size) break
            p++
            val n = ((hvcc[p].toInt() and 0xFF) shl 8) or (hvcc[p + 1].toInt() and 0xFF)
            p += 2
            for (i in 0 until n) {
                if (p + 2 > hvcc.size) break
                val len = ((hvcc[p].toInt() and 0xFF) shl 8) or (hvcc[p + 1].toInt() and 0xFF)
                p += 2
                if (len <= 0 || p + len > hvcc.size) break
                out.write(byteArrayOf(0, 0, 0, 1))
                out.write(hvcc, p, len)
                p += len
            }
        }
        return if (out.size() == 0) null else out.toByteArray()
    }

    /** 4 字节长度前缀 → Annex-B 起始码 */
    private fun toAnnexB(src: ByteArray): ByteArray {
        val out = java.io.ByteArrayOutputStream(src.size + 64)
        var p = 0
        while (p + 4 <= src.size) {
            val len = ((src[p].toInt() and 0xFF) shl 24) or ((src[p + 1].toInt() and 0xFF) shl 16) or
                ((src[p + 2].toInt() and 0xFF) shl 8) or (src[p + 3].toInt() and 0xFF)
            if (len <= 0 || p + 4 + len > src.size) break
            out.write(byteArrayOf(0, 0, 0, 1))
            out.write(src, p + 4, len)
            p += 4 + len
        }
        return out.toByteArray()
    }

    private fun dataOf(d: ByteArray, idat: Int, l: Loc): ByteArray? =
        if (l.method == 1 || (l.method == 0 && l.dataRef == 1)) slice(d, idat + l.off, l.len)
        else slice(d, l.off, l.len)

    private fun readN(d: ByteArray, p: Int, n: Int): Int {
        var v = 0
        for (i in 0 until n) v = (v shl 8) or (d[p + i].toInt() and 0xFF)
        return v
    }

    private fun box(d: ByteArray, from: Int, to: Int, type: String): Pair<Int, Int>? {
        var p = from
        while (p + 8 <= to) {
            var sz = u32(d, p)
            var hdr = 8
            if (sz == 1) { sz = u32(d, p + 8); hdr = 16 }
            if (sz < 8) return null
            if (String(d, p + 4, 4, Charsets.US_ASCII) == type) return (p + hdr) to (p + sz).coerceAtMost(to)
            p += sz
        }
        return null
    }

    private fun slice(d: ByteArray, off: Int, len: Int): ByteArray? =
        if (off < 0 || len <= 0 || off + len > d.size) null else d.copyOfRange(off, off + len)

    private fun u16(d: ByteArray, p: Int) = ((d[p].toInt() and 0xFF) shl 8) or (d[p + 1].toInt() and 0xFF)
    private fun u32(d: ByteArray, p: Int): Int =
        ((d[p].toInt() and 0xFF) shl 24) or ((d[p + 1].toInt() and 0xFF) shl 16) or
            ((d[p + 2].toInt() and 0xFF) shl 8) or (d[p + 3].toInt() and 0xFF)
    private fun s32(d: ByteArray, p: Int) = u32(d, p)
}
