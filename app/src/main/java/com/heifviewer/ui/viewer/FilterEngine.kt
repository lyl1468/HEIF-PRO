package com.heifviewer.ui.viewer

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.util.Half
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min

/** 一款富士胶片模拟预设：名字 + assets/luts 里的 F-Log2 → 该胶片 的官方 3D LUT */
data class FujiPreset(val id: String, val name: String, val asset: String)

/**
 * 富士滤镜引擎。
 *
 * 两条输入管线：
 * 1) 直通（HLG / PQ，[LinearImage]）：原始 HDR 像素 → native 直接输出线性 F-Gamut（BT.2020 原色，
 *    1.0=203nit，不再先折 BT.709 再裁负值）→ F-Log2 编码（x 允许 >1，不裁 1.0）→ 33³ LUT → sRGB 8bit。
 *    高光落在 F-Log2 0.568–0.74，LUT 的肩部正常输出 210–245，不再被 8bit SDR 底图压两次。
 * 2) SDR 底图（JPG / HEIC / 非 HDR）：sRGB 8bit → 线性 → gamma 0.88 + 高光肩部展开（0.001 黑位抬升）
 *    → BT.709→F-Gamut（P3 用 P3→F-Gamut）→ F-Log2 → LUT → sRGB。
 *    增益图 HDR 锚定失败时统一退回这条 SDR 底图路径，不再保留旧 knee / 整图均值缩放兜底。
 */
object FujiLuts {

    private const val N = 33
    private const val N3 = N * N * N

    /**
     * 线性浮点图：1.0 = 203nit，HLG 高光可到 4.926。
     * [fgamut] = true 时已经是线性 F-Gamut（BT.2020 原色），直接编码 F-Log2；
     * false 时是 BT.709 原色（查看器普通 HDR 解码输出），需要先过 BT.709→F-Gamut 矩阵。
     */
    const val GAMUT_709 = 0   // BT.709 / sRGB 原色
    const val GAMUT_P3 = 1    // Display P3 原色
    const val GAMUT_F = 2     // F-Gamut / BT.2020 原色（native HLG/PQ 直出）

    class LinearImage(val w: Int, val h: Int, val rgb: FloatArray, val gamut: Int = GAMUT_F)

    /** 官方 GFX ETERNA 55 v1.10 的 10 款胶片模拟（33 格 F-Log2 LUT，和官网文件逐字节一致） */
    val presets: List<FujiPreset> = listOf(
        FujiPreset("provia", "PROVIA", "provia.cube"),
        FujiPreset("velvia", "Velvia", "velvia.cube"),
        FujiPreset("astia", "ASTIA", "astia.cube"),
        FujiPreset("classic_chrome", "Classic Chrome", "classic_chrome.cube"),
        FujiPreset("reala_ace", "REALA ACE", "reala_ace.cube"),
        FujiPreset("classic_neg", "Classic Neg", "classic_neg.cube"),
        FujiPreset("pro_neg_std", "PRO Neg. Std", "pro_neg_std.cube"),
        FujiPreset("eterna", "ETERNA", "eterna.cube"),
        FujiPreset("eterna_bb", "Eterna Bleach Bypass", "eterna_bb.cube"),
        FujiPreset("acros", "ACROS", "acros.cube")
    )

    /** 统一编辑层里的特殊编号：仅用查看器 SDR 管线输出普通 SDR，不套 LUT */
    val sdrSelection: Int get() = presets.size + 1

    private val cache = HashMap<String, FloatArray>()
    private val pool = Executors.newFixedThreadPool(4)

    // BT.709 → F-Gamut（= BT.2020 原色，D65）
    private const val M00 = 0.627404f; private const val M01 = 0.329283f; private const val M02 = 0.043313f
    private const val M10 = 0.069097f; private const val M11 = 0.919540f; private const val M12 = 0.011362f
    private const val M20 = 0.016391f; private const val M21 = 0.088013f; private const val M22 = 0.895595f

    // Display P3 → F-Gamut (BT.2020 原色, D65)。P3 和 sRGB 用同一套传输函数，只差原色，
    // 直接把 P3 线性光转到 F-Gamut，比先折成 sRGB 8bit 保留更多红/绿/青的广色域信息。
    private const val P00 = 0.753833f; private const val P01 = 0.198597f; private const val P02 = 0.047570f
    private const val P10 = 0.045744f; private const val P11 = 0.941777f; private const val P12 = 0.012479f
    private const val P20 = -0.001210f; private const val P21 = 0.017602f; private const val P22 = 0.983609f

    private const val KIND_SRGB = 0
    private const val KIND_P3 = 1

    private val srgbDec = FloatArray(256) { i ->
        val v = i / 255f
        if (v <= 0.04045f) v / 12.92f else Math.pow(((v + 0.055f) / 1.055f).toDouble(), 2.4).toFloat()
    }

    // SDR 成片（8bit JPEG/HEIC/增益图 SDR 底图）→ F-Log2 LUT 输入的场景线性近似。
    // 1.5.167 的 gamma 0.83 只把中灰抬亮，SDR 白点停在 F-Log2≈0.568（Velvia 输出约 209），
    // 高光肩部 0.57–0.74 完全用不到，观感发平发闷。
    // 1.5.170：中灰 gamma 收到 0.88（避免中间调过亮）；高光肩部不再逐通道抬，而是按线性亮度统一
    // 缩放 RGB（T=0.50→峰值 2.0）。逐通道抬会把原本已接近顶部的蓝天空单通道顶到 255 裁切；
    // 按亮度抬只作用于真正的高亮区（云、灯光、白色/浅色高光），蓝天/高饱和色保持原样，
    // 同时不改变 RGB 比例，色相不漂移。256 级查表 + 一次亮度缩放，逐像素开销可忽略。
    const val SDR_LOG_GAMMA = 0.88f
    const val SDR_LOG_LIFT = 0.001f
    const val SDR_HI_KNEE = 0.50f
    const val SDR_HI_PEAK = 2.0f
    private val sdrSceneDec = FloatArray(256) { i ->
        Math.pow(srgbDec[i].toDouble(), SDR_LOG_GAMMA.toDouble()).toFloat() + SDR_LOG_LIFT
    }
    fun sdrScene8(v: Int): Float = sdrSceneDec[v and 255]

    /** SDR 高光肩部的亮度增益：返回 1 表示不动；高亮区按线性亮度二次抬起，RGB 同乘保持色相。 */
    fun sdrHiScale(r: Float, g: Float, b: Float, p3: Boolean): Float {
        val l = if (p3) 0.228975f * r + 0.691739f * g + 0.079287f * b
                else 0.2126f * r + 0.7152f * g + 0.0722f * b
        if (l <= SDR_HI_KNEE) return 1f
        val t = ((l - SDR_HI_KNEE) / (1f + SDR_LOG_LIFT - SDR_HI_KNEE)).coerceAtMost(1f)
        return (l + (SDR_HI_PEAK - (1f + SDR_LOG_LIFT)) * t * t) / l
    }

    // ------------------------------------------------------------ 滤镜强度（0–100）

    private val srgbEncLut = IntArray(4097) { i ->
        val v = i / 4096f
        val e = if (v <= 0.0031308f) 12.92f * v else 1.055f * Math.pow(v.toDouble(), 1.0 / 2.4).toFloat() - 0.055f
        (e * 255f + 0.5f).toInt().coerceIn(0, 255)
    }

    /**
     * 按强度混合「原图展示像素」和「100% 滤镜结果像素」：
     * 两端严格保留原像素，中间在线性 sRGB 光里插值（避免 gamma 空间硬混导致暗部抬灰/高光突变）。
     * 原图若是 Display P3，先把基准色换算到 sRGB 线性光再混合，保证 0% 与查看器观感一致。
     */
    fun mixDisplay(baseArgb: Int, filterArgb: Int, t: Float, baseP3: Boolean): Int {
        if (t >= 1f) return filterArgb
        if (t <= 0f && !baseP3) return baseArgb
        var br = srgbDec[(baseArgb ushr 16) and 255]
        var bg = srgbDec[(baseArgb ushr 8) and 255]
        var bb = srgbDec[baseArgb and 255]
        if (baseP3) {
            val pr = br; val pg = bg; val pb = bb
            br = (1.2249401f * pr - 0.2249404f * pg).coerceIn(0f, 1f)
            bg = (-0.0420569f * pr + 1.0420571f * pg).coerceIn(0f, 1f)
            bb = (-0.0196376f * pr - 0.0786361f * pg + 1.0982735f * pb).coerceIn(0f, 1f)
        }
        if (t <= 0f) {
            return (0xFF shl 24) or (srgbEncLut[(br * 4096f).toInt().coerceIn(0, 4096)] shl 16) or
                    (srgbEncLut[(bg * 4096f).toInt().coerceIn(0, 4096)] shl 8) or
                    srgbEncLut[(bb * 4096f).toInt().coerceIn(0, 4096)]
        }
        val fr = srgbDec[(filterArgb ushr 16) and 255]
        val fg = srgbDec[(filterArgb ushr 8) and 255]
        val fb = srgbDec[filterArgb and 255]
        val rr = (br + (fr - br) * t).coerceIn(0f, 1f)
        val rg = (bg + (fg - bg) * t).coerceIn(0f, 1f)
        val rb = (bb + (fb - bb) * t).coerceIn(0f, 1f)
        return (0xFF shl 24) or (srgbEncLut[(rr * 4096f).toInt().coerceIn(0, 4096)] shl 16) or
                (srgbEncLut[(rg * 4096f).toInt().coerceIn(0, 4096)] shl 8) or
                srgbEncLut[(rb * 4096f).toInt().coerceIn(0, 4096)]
    }

    /**
     * 预览用：把 [filtered]（100% 滤镜结果）按 [strength] 0–100 混向 [base]（原图展示底图）。
     * 直接把混合结果写回 [filtered] 并返回同一对象；strength=100 原样返回，不增加额外拷贝。
     */
    fun applyPreviewWithStrength(base: Bitmap, filtered: Bitmap, strength: Int): Bitmap {
        if (strength >= 100) return filtered
        val t = strength.coerceIn(0, 100) / 100f
        val b = if (base.width == filtered.width && base.height == filtered.height) base
        else Bitmap.createScaledBitmap(base, filtered.width, filtered.height, true)
        return try {
            val w = filtered.width
            val h = filtered.height
            val baseKind = sdrKind(b).let { if (it < 0) KIND_SRGB else it }
            val bp = readPixels(b, w, h, baseKind)
            val fp = IntArray(w)
            val out = IntArray(w)
            val p3 = baseKind == KIND_P3
            var y = 0
            while (y < h) {
                filtered.getPixels(fp, 0, w, 0, y, w, 1)
                val baseRow = y * w
                for (x in 0 until w) out[x] = mixDisplay(bp[baseRow + x], fp[x], t, p3)
                filtered.setPixels(out, 0, w, 0, y, w, 1)
                y++
            }
            filtered
        } finally {
            if (b !== base && !b.isRecycled) b.recycle()
        }
    }

    /** 读 .cube 文本并解析成 [b][g][r][3] 的 float 表（红线变化最快，和 .cube 规范一致） */
    fun load(context: Context, preset: FujiPreset): FloatArray {
        synchronized(cache) { cache[preset.id]?.let { return it } }
        val data = FloatArray(N3 * 3)
        var n = 0
        context.assets.open("luts/${preset.asset}").bufferedReader().use { br ->
            while (true) {
                val line = br.readLine() ?: break
                val s = line.trim()
                if (s.isEmpty() || s[0] == '#') continue
                val c0 = s[0]
                if (c0 == 'L' || c0 == 'T' || c0 == 'D' || c0 == 'l') continue // LUT_3D_SIZE / TITLE / DOMAIN_*
                val p1 = s.indexOf(' ')
                if (p1 <= 0) continue
                val p2 = s.indexOf(' ', p1 + 1)
                if (p2 <= 0) continue
                val r = s.substring(0, p1).toFloatOrNull() ?: continue
                val g = s.substring(p1 + 1, p2).toFloatOrNull() ?: continue
                val b = s.substring(p2 + 1).trim().toFloatOrNull() ?: continue
                if (n + 2 >= data.size) break
                data[n++] = r; data[n++] = g; data[n++] = b
            }
        }
        synchronized(cache) { cache[preset.id] = data }
        return data
    }

    // ------------------------------------------------------------ 直通线性底图

    /**
     * 把 native 解出的 RGBA_F16 转成 FloatArray，丢掉 alpha。
     * 只 copyPixelsToBuffer 读原始半浮点，不走 getPixels（那条会转成 8bit sRGB）。
     * @param fgamut 滤镜链路 native 直接输出线性 F-Gamut（不再折 BT.709），传 true
     */
    fun toLinear(src: Bitmap, fgamut: Boolean = false, gamut: Int = -1): LinearImage? {
        if (src.config != Bitmap.Config.RGBA_F16) return null
        val w = src.width
        val h = src.height
        val cnt = w * h
        val bytes = cnt * 8
        return try {
            val buf = ByteBuffer.allocateDirect(bytes).order(ByteOrder.nativeOrder())
            src.copyPixelsToBuffer(buf)
            buf.rewind()
            val raw = ShortArray(cnt * 4)
            buf.asShortBuffer().get(raw)
            val rgb = FloatArray(cnt * 3)
            var si = 0
            var di = 0
            while (si < raw.size) {
                rgb[di] = Half.toFloat(raw[si])
                rgb[di + 1] = Half.toFloat(raw[si + 1])
                rgb[di + 2] = Half.toFloat(raw[si + 2])
                si += 4
                di += 3
            }
            val g = if (gamut >= 0) gamut else if (fgamut) GAMUT_F else GAMUT_709
            LinearImage(w, h, rgb, gamut = g)
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * 直通管线：线性 F-Gamut 浮点 → F-Log2（允许 >1，不裁 1.0）→ LUT → sRGB 8bit。
     * @param maxDim 超过这个长边就线性域盒式降采样（滤镜条缩略图 maxDim=200 走这里）
     */
    fun applyLinear(lin: LinearImage, lut: FloatArray, maxDim: Int = 1600): Bitmap {
        val src = if (max(lin.w, lin.h) > maxDim) downscaleLinear(lin, maxDim) else lin
        val w = src.w
        val h = src.h
        val out = IntArray(w * h)
        runParallel(h) { y0, y1 ->
            convertRowsLinear(src.rgb, out, w, y0, y1, lut, src.gamut)
        }
        return Bitmap.createBitmap(out, w, h, Bitmap.Config.ARGB_8888).apply {
            setHasAlpha(false)
        }
    }

    /** 线性底图缩到长边 <= maxDim（滤镜条缩略图先缩一次，10 款滤镜共用，别每款各缩一遍） */
    fun scaled(lin: LinearImage, maxDim: Int): LinearImage =
        if (max(lin.w, lin.h) > maxDim) downscaleLinear(lin, maxDim) else lin

    private fun downscaleLinear(src: LinearImage, maxDim: Int): LinearImage {
        val s = maxDim.toFloat() / max(src.w, src.h)
        val tw = max(1, (src.w * s + 0.5f).toInt())
        val th = max(1, (src.h * s + 0.5f).toInt())
        val x0 = IntArray(tw); val x1 = IntArray(tw)
        for (dx in 0 until tw) {
            x0[dx] = (dx.toLong() * src.w / tw).toInt()
            x1[dx] = max(x0[dx] + 1, (((dx + 1).toLong() * src.w + tw - 1) / tw).toInt()).coerceAtMost(src.w)
        }
        val out = FloatArray(tw * th * 3)
        val sw = src.w
        for (dy in 0 until th) {
            val y0 = (dy.toLong() * src.h / th).toInt()
            val y1 = max(y0 + 1, (((dy + 1).toLong() * src.h + th - 1) / th).toInt()).coerceAtMost(src.h)
            for (dx in 0 until tw) {
                var r = 0f; var g = 0f; var b = 0f
                for (y in y0 until y1) {
                    var idx = (y * sw + x0[dx]) * 3
                    for (x in x0[dx] until x1[dx]) {
                        r += src.rgb[idx]; g += src.rgb[idx + 1]; b += src.rgb[idx + 2]
                        idx += 3
                    }
                }
                val inv = 1f / ((y1 - y0) * (x1[dx] - x0[dx]))
                val oi = (dy * tw + dx) * 3
                out[oi] = r * inv; out[oi + 1] = g * inv; out[oi + 2] = b * inv
            }
        }
        return LinearImage(tw, th, out, src.gamut)
    }

    private fun convertRowsLinear(rgb: FloatArray, out: IntArray, w: Int, y0: Int, y1: Int,
                                  lut: FloatArray, gamut: Int) {
        for (y in y0 until y1) {
            val row = y * w
            for (x in 0 until w) {
                val pi = (row + x) * 3
                val lr = rgb[pi]; val lg = rgb[pi + 1]; val lb = rgb[pi + 2]
                val er: Float; val eg: Float; val eb: Float
                when (gamut) {
                    GAMUT_F -> { er = flog2(lr); eg = flog2(lg); eb = flog2(lb) }
                    GAMUT_P3 -> {
                        er = flog2(P00 * lr + P01 * lg + P02 * lb)
                        eg = flog2(P10 * lr + P11 * lg + P12 * lb)
                        eb = flog2(P20 * lr + P21 * lg + P22 * lb)
                    }
                    else -> {
                        er = flog2(M00 * lr + M01 * lg + M02 * lb)
                        eg = flog2(M10 * lr + M11 * lg + M12 * lb)
                        eb = flog2(M20 * lr + M21 * lg + M22 * lb)
                    }
                }
                out[row + x] = lookupPack(lut, er, eg, eb, x, y)
            }
        }
    }

    /** 位图的原色种类（sRGB/Display P3；其它广色域返回 -1） */
    fun gamutKindOf(src: Bitmap): Int = when (sdrKind(src)) {
        KIND_SRGB -> GAMUT_709
        KIND_P3 -> GAMUT_P3
        else -> -1
    }

    // ------------------------------------------------------------ SDR 底图管线

    /** 判源 SDR 位图的原色：0=sRGB/未知、1=Display P3、-1=其它广色域需退回 Canvas 折 sRGB */
    private fun sdrKind(src: Bitmap): Int {
        val cs = src.colorSpace
        if (cs == null || cs.isSrgb) return KIND_SRGB
        val rgb = cs as? ColorSpace.Rgb ?: return -1
        val p = runCatching { rgb.primaries }.getOrNull() ?: return -1
        if (p.size < 6) return -1
        // Display P3 (D65): R(0.680,0.320) G(0.265,0.690) B(0.150,0.060)
        val dp3 = kotlin.math.abs(p[0] - 0.680f) < 0.012f && kotlin.math.abs(p[1] - 0.320f) < 0.012f &&
            kotlin.math.abs(p[2] - 0.265f) < 0.012f && kotlin.math.abs(p[3] - 0.690f) < 0.012f &&
            kotlin.math.abs(p[4] - 0.150f) < 0.012f && kotlin.math.abs(p[5] - 0.060f) < 0.012f
        return if (dp3) KIND_P3 else -1
    }

    /** 非 sRGB/P3 的其它 ICC 广色域兜底：Canvas 色彩管理折到 sRGB 8bit（仅此一处保留） */
    private fun convertToSrgb(src: Bitmap): Bitmap? = try {
        val cs = ColorSpace.get(ColorSpace.Named.SRGB)
        val conv = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888, false, cs)
        android.graphics.Canvas(conv).drawBitmap(
            src, 0f, 0f,
            android.graphics.Paint().apply { isFilterBitmap = true }
        )
        conv
    } catch (_: Throwable) {
        null
    }

    /**
     * 对一张 SDR 底图套 LUT（JPG / HEIC / 非 HDR 的显示底图）。
     * sRGB 与 Display P3 都不折 sRGB：直接在源原色的线性光里做亮度膝点，再转 F-Gamut 进 LUT，
     * 保留 P3 广色域并避免多一次 8bit 量化。
     * @param maxDim 超过这个长边就先缩下来再套（预览够用，速度差好几倍）
     */
    fun apply(src: Bitmap, lut: FloatArray, maxDim: Int = 1600): Bitmap {
        val k0 = sdrKind(src)
        var base = src
        var kind = k0
        if (k0 < 0) {
            base = convertToSrgb(src) ?: src
            kind = KIND_SRGB
        }
        val m = max(base.width, base.height)
        if (m > maxDim) {
            val s = maxDim.toFloat() / m
            val w = max(1, (base.width * s + 0.5f).toInt())
            val h = max(1, (base.height * s + 0.5f).toInt())
            val scaled = Bitmap.createScaledBitmap(base, w, h, true)
            if (base !== src) base.recycle()
            base = scaled
        }
        val w = base.width
        val h = base.height
        val px = readPixels(base, w, h, kind)
        val out = IntArray(w * h)
        runParallel(h) { y0, y1 ->
            convertRows(px, out, w, y0, y1, lut, kind, 0)
        }
        if (base !== src) base.recycle()
        return Bitmap.createBitmap(out, w, h, Bitmap.Config.ARGB_8888).apply {
            setHasAlpha(false)
        }
    }

    /**
     * 读整图像素：P3 位图必须走 copyPixelsToBuffer —— Android 的 getPixels 会把 Display P3
     * 转成 sRGB 打包值，之后若再按 P3→F-Gamut 矩阵处理，等于 P3 原色被套了两次，红黄会过饱和并
     * 把高光再顶高一截。sRGB 位图仍走 getPixels（结果相同、开销更低）。
     */
    private fun readPixels(base: Bitmap, w: Int, h: Int, kind: Int): IntArray {
        val px = IntArray(w * h)
        if (kind == KIND_P3 && base.config == Bitmap.Config.ARGB_8888) {
            val buf = ByteBuffer.allocate(w * h * 4).order(ByteOrder.nativeOrder())
            base.copyPixelsToBuffer(buf)
            val a = buf.array()
            var i = 0; var j = 0
            while (i < px.size) {
                px[i] = (0xFF shl 24) or ((a[j].toInt() and 255) shl 16) or
                        ((a[j + 1].toInt() and 255) shl 8) or (a[j + 2].toInt() and 255)
                i++; j += 4
            }
        } else {
            base.getPixels(px, 0, w, 0, 0, w, h)
        }
        return px
    }

    /** 按条带读 P3 原始编码值：createBitmap 子区域保留原色域，避免为 8K 图额外分配整张原始缓冲。 */
    private fun readP3Band(base: Bitmap, y: Int, rows: Int, w: Int, buf: ByteBuffer, px: IntArray) {
        val bandBmp = Bitmap.createBitmap(base, 0, y, w, rows)
        buf.clear()
        bandBmp.copyPixelsToBuffer(buf)
        bandBmp.recycle()
        val a = buf.array()
        var i = 0; var j = 0
        val n = w * rows
        while (i < n) {
            px[i] = (0xFF shl 24) or ((a[j].toInt() and 255) shl 16) or
                    ((a[j + 1].toInt() and 255) shl 8) or (a[j + 2].toInt() and 255)
            i++; j += 4
        }
    }

    private fun convertRows(px: IntArray, out: IntArray, w: Int, y0: Int, y1: Int,
                            lut: FloatArray, kind: Int, ditherRow0: Int, strength: Int = 100) {
        for (y in y0 until y1) {
            val row = y * w
            val dy = ditherRow0 + y
            for (x in 0 until w) {
                val c = px[row + x]
                // 已线性化并做 SDR→F-Log2 场景曲线（gamma 0.88 + 按亮度的高光肩部展开），不再叠旧 knee。
                val sr0 = sdrSceneDec[(c ushr 16) and 255]
                val sg0 = sdrSceneDec[(c ushr 8) and 255]
                val sb0 = sdrSceneDec[c and 255]
                val hs = sdrHiScale(sr0, sg0, sb0, kind == KIND_P3)
                val sr = sr0 * hs; val sg = sg0 * hs; val sb = sb0 * hs
                val er: Float; val eg: Float; val eb: Float
                if (kind == KIND_P3) {
                    er = flog2(P00 * sr + P01 * sg + P02 * sb)
                    eg = flog2(P10 * sr + P11 * sg + P12 * sb)
                    eb = flog2(P20 * sr + P21 * sg + P22 * sb)
                } else {
                    er = flog2(M00 * sr + M01 * sg + M02 * sb)
                    eg = flog2(M10 * sr + M11 * sg + M12 * sb)
                    eb = flog2(M20 * sr + M21 * sg + M22 * sb)
                }
                val q = lookupPack(lut, er, eg, eb, x, dy)
                out[row + x] = if (strength >= 100) q
                else mixDisplay(c, q, strength.coerceIn(0, 100) / 100f, kind == KIND_P3)
            }
        }
    }

    /**
     * 另存副本（SDR 原图：JPG / HEIC / 非 HDR）：和 [apply] 同一套算法，但按 128 行分带写进输出位图，
     * 不额外分配整张 px/out 数组 —— 7008 级原图也吃得下。
     */
    fun applySdrFull(src: Bitmap, lut: FloatArray, strength: Int = 100): Bitmap {
        val outBmp = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
        if (!applySdrInto(src, lut, outBmp, 0, strength)) {
            outBmp.recycle()
            throw IllegalStateException("SDR 滤镜写入失败")
        }
        return outBmp
    }

    /**
     * 把一块 SDR 源（整图或横向条带）套 LUT 后写进 [outBmp] 的 [dstY] 行起。
     * 逐条带调用即可拼出原分辨率副本，峰值内存只有"输出位图 + 一块条带"。
     */
    fun applySdrInto(src: Bitmap, lut: FloatArray, outBmp: Bitmap, dstY: Int, strength: Int = 100): Boolean {
        val k0 = sdrKind(src)
        var base = src
        var kind = k0
        if (k0 < 0) {
            base = convertToSrgb(src) ?: src
            kind = KIND_SRGB
        }
        val w = base.width
        val h = base.height
        if (w <= 0 || h <= 0 || dstY < 0 || dstY + h > outBmp.height) {
            if (base !== src) base.recycle()
            return false
        }
        val band = 128
        val inPx = IntArray(w * band)
        val outPx = IntArray(w * band)
        val p3 = kind == KIND_P3 && base.config == Bitmap.Config.ARGB_8888
        val p3Buf = if (p3) ByteBuffer.allocate(w * band * 4).order(ByteOrder.nativeOrder()) else null
        var y = 0
        while (y < h) {
            val rows = min(band, h - y)
            if (p3) readP3Band(base, y, rows, w, p3Buf!!, inPx)
            else base.getPixels(inPx, 0, w, 0, y, w, rows)
            runParallel(rows) { y0, y1 -> convertRows(inPx, outPx, w, y0, y1, lut, kind, dstY + y, strength) }
            outBmp.setPixels(outPx, 0, w, 0, dstY + y, w, rows)
            y += rows
        }
        if (base !== src) base.recycle()
        return true
    }

    /**
     * 另存副本（HLG / PQ 直通线性）：直接读 RGBA_F16 位图的原始半浮点，
     * 按 128 行分带做 F-Log2 → LUT → 写入输出位图；不落整张 FloatArray，省内存。
     * @param fgamut true 表示输入已经是线性 F-Gamut（滤镜链路 native 直出），跳过 709→F-Gamut 矩阵
     */
    fun applyLinearF16Full(src: Bitmap, lut: FloatArray, fgamut: Boolean = false,
                           gamut: Int = -1, strength: Int = 100, baseStrip: Bitmap? = null): Bitmap? {
        if (src.config != Bitmap.Config.RGBA_F16) return null
        val w = src.width
        val h = src.height
        if (w <= 0 || h <= 0) return null
        val outBmp = try {
            Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        } catch (_: Throwable) {
            return null
        }
        if (!applyLinearF16Into(src, lut, outBmp, 0, fgamut, gamut, strength, baseStrip)) {
            outBmp.recycle()
            return null
        }
        return outBmp
    }

    /**
     * 把一块 RGBA_F16 线性源（整图或横向条带）套 LUT 后写进 [outBmp] 的 [dstY] 行起。
     * 条带尺寸下 copyPixelsToBuffer 只有几十 MB，整张 7008×4672 原图也不会爆内存。
     */
    fun applyLinearF16Into(src: Bitmap, lut: FloatArray, outBmp: Bitmap, dstY: Int,
                           fgamut: Boolean = false, gamut: Int = -1,
                           strength: Int = 100, baseStrip: Bitmap? = null): Boolean {
        if (src.config != Bitmap.Config.RGBA_F16) return false
        val w = src.width
        val h = src.height
        if (w <= 0 || h <= 0 || dstY < 0 || dstY + h > outBmp.height) return false
        val str = strength.coerceIn(0, 100)
        val baseKind = if (str < 100 && baseStrip != null) sdrKind(baseStrip).let { if (it < 0) KIND_SRGB else it } else KIND_SRGB
        val basePx: IntArray? = if (str < 100) {
            val bs = baseStrip ?: return false
            if (bs.width != w || bs.height != h) return false
            readPixels(bs, w, h, baseKind)
        } else null
        val buf = try {
            ByteBuffer.allocateDirect(w * h * 8).order(ByteOrder.nativeOrder())
        } catch (_: Throwable) {
            return false
        }
        try {
            src.copyPixelsToBuffer(buf)
        } catch (_: Throwable) {
            return false
        }
        buf.rewind()
        val sb = buf.asShortBuffer()
        val band = 128
        val outPx = IntArray(w * band)
        val kind = if (gamut >= 0) gamut else if (fgamut) GAMUT_F else GAMUT_709
        var y = 0
        while (y < h) {
            val rows = min(band, h - y)
            runParallel(rows) { ry0, ry1 ->
                for (ry in ry0 until ry1) {
                    val yy = y + ry
                    val rowBase = yy * w
                    val ob = ry * w
                    for (x in 0 until w) {
                        val si = (rowBase + x) * 4
                        val lr = Half.toFloat(sb.get(si))
                        val lg = Half.toFloat(sb.get(si + 1))
                        val lb = Half.toFloat(sb.get(si + 2))
                        val er: Float; val eg: Float; val eb: Float
                        when (kind) {
                            GAMUT_F -> { er = flog2(lr); eg = flog2(lg); eb = flog2(lb) }
                            GAMUT_P3 -> {
                                er = flog2(P00 * lr + P01 * lg + P02 * lb)
                                eg = flog2(P10 * lr + P11 * lg + P12 * lb)
                                eb = flog2(P20 * lr + P21 * lg + P22 * lb)
                            }
                            else -> {
                                er = flog2(M00 * lr + M01 * lg + M02 * lb)
                                eg = flog2(M10 * lr + M11 * lg + M12 * lb)
                                eb = flog2(M20 * lr + M21 * lg + M22 * lb)
                            }
                        }
                        val q = lookupPack(lut, er, eg, eb, x, dstY + yy)
                        outPx[ob + x] = if (str >= 100) q
                        else mixDisplay(basePx!![rowBase + x], q, str / 100f, baseKind == KIND_P3)
                    }
                }
            }
            outBmp.setPixels(outPx, 0, w, 0, dstY + y, w, rows)
            y += rows
        }
        return true
    }

    // ------------------------------------------------------------ 公共：F-Log2 → 33³ LUT → 8bit

    /**
     * 四面体插值（3D LUT 标准做法，比三线性少读一半节点、彩色边缘更准）+ 4×4 Bayer 抖动防高光渐变断层，
     * 打包成 ARGB_8888。抖动幅度 ±0.47 级，纯黑/纯白不会翻车。
     */
    private fun lookupPack(lut: FloatArray, er: Float, eg: Float, eb: Float, x: Int, y: Int): Int {
        val cr = clamp01(er) * (N - 1)
        val cg = clamp01(eg) * (N - 1)
        val cb = clamp01(eb) * (N - 1)
        val r0 = min(cr.toInt(), N - 2); val g0 = min(cg.toInt(), N - 2); val b0 = min(cb.toInt(), N - 2)
        val fr = cr - r0; val fg = cg - g0; val fb = cb - b0

        val base = ((b0 * N + g0) * N + r0) * 3
        val i1: Int; val i2: Int; val i3: Int
        val d1: Float; val d2: Float; val d3: Float
        if (fr >= fg) {
            if (fg >= fb) {              // r >= g >= b
                i1 = base + SR; i2 = i1 + SG; i3 = i2 + SB; d1 = fr; d2 = fg; d3 = fb
            } else if (fr >= fb) {       // r >= b > g
                i1 = base + SR; i2 = i1 + SB; i3 = i2 + SG; d1 = fr; d2 = fb; d3 = fg
            } else {                     // b > r >= g
                i1 = base + SB; i2 = i1 + SR; i3 = i2 + SG; d1 = fb; d2 = fr; d3 = fg
            }
        } else {
            if (fb >= fg) {              // b > g > r
                i1 = base + SB; i2 = i1 + SG; i3 = i2 + SR; d1 = fb; d2 = fg; d3 = fr
            } else if (fb >= fr) {       // g > b > r
                i1 = base + SG; i2 = i1 + SB; i3 = i2 + SR; d1 = fg; d2 = fb; d3 = fr
            } else {                     // g > r > b
                i1 = base + SG; i2 = i1 + SR; i3 = i2 + SB; d1 = fg; d2 = fr; d3 = fb
            }
        }
        val d = BAYER4[(y and 3) * 4 + (x and 3)]
        var ir = 0; var ig = 0; var ib = 0
        for (ch in 0..2) {
            val a = lut[base + ch]
            val b = lut[i1 + ch]
            val c = lut[i2 + ch]
            val e = lut[i3 + ch]
            val v = a + (b - a) * d1 + (c - b) * d2 + (e - c) * d3
            val q = (clamp01(v) * 255f + 0.5f + d).toInt().coerceIn(0, 255)
            when (ch) {
                0 -> ir = q
                1 -> ig = q
                else -> ib = q
            }
        }
        return (0xFF shl 24) or (ir shl 16) or (ig shl 8) or ib
    }

    private const val SR = 3
    private const val SG = N * 3
    private const val SB = N * N * 3

    /** 4×4 Bayer 阈值（单位：8bit 级），均值 0，范围 ±0.469 */
    private val BAYER4 = floatArrayOf(
        -0.46875f, 0.03125f, -0.34375f, 0.15625f,
        0.28125f, -0.21875f, 0.40625f, -0.09375f,
        -0.28125f, 0.21875f, -0.40625f, 0.09375f,
        0.46875f, -0.03125f, 0.34375f, -0.15625f
    )

    private inline fun runParallel(h: Int, crossinline block: (Int, Int) -> Unit) {
        val threads = 4
        val band = (h + threads - 1) / threads
        val latch = CountDownLatch(threads)
        for (t in 0 until threads) {
            val y0 = t * band
            val y1 = min(h, y0 + band)
            pool.execute {
                try {
                    if (y0 < y1) block(y0, y1)
                } finally {
                    latch.countDown()
                }
            }
        }
        latch.await()
    }

    private fun clamp01(v: Float): Float = if (v < 0f) 0f else if (v > 1f) 1f else v

    /**
     * F-Log2 编码。输入是场景线性光（1.0 = 203nit 参考白，允许 >1：HLG 峰值 4.926、
     * SDR 膝点展开后到 4.0），**不能把输入 clamp 到 1.0**——那会把 HLG 高光全压回 0.568。
     */
    private fun flog2(xIn: Float): Float {
        val x = if (xIn < 0f) 0f else min(xIn, 50f)
        return if (x >= 0.000889f) {
            val a = 5.555556f; val b = 0.064829f; val c = 0.245281f; val d = 0.384316f
            clamp01(c * (ln(a * x + b) * 0.43429448f) + d)
        } else {
            clamp01(8.799461f * x + 0.092864f)
        }
    }
}