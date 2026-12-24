package com.heifviewer.ui.viewer

import android.graphics.Bitmap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

private external fun applyToneLutNative(
    src: IntArray, dst: IntArray, lut: LongArray, w: Int, h: Int, y0: Int, y1: Int
)

private val toneLutReady: Boolean by lazy {
    runCatching { System.loadLibrary("tonelut") }.isSuccess
}

private const val TONE_LUM_RANGE = 0.18f
private const val TONE_SAT_RANGE = 1.0f

/**
 * 影调微调参数：阴影 / 中间调 / 高光三区，每区 亮度 / 饱和度 / 色相 / 色相强度。
 * 数值约定：亮度、饱和度为 -100..100；色相为 0..359（色轮角度）；色相强度 0..100（圆心到边缘）。
 * 分区亮度沿用 OKLab L 偏移（±0.18）；饱和度直接缩放 OKLCH 色度（-100 灰、+100 双倍）；
 * 色相强度把该区颜色朝目标色相牵引，圆心不改色、边缘影响最大。
 */
data class ToneSettings(
    val sLum: Int = 0, val sSat: Int = 0, val sHue: Int = 0, val sAmt: Int = 0,
    val mLum: Int = 0, val mSat: Int = 0, val mHue: Int = 0, val mAmt: Int = 0,
    val hLum: Int = 0, val hSat: Int = 0, val hHue: Int = 0, val hAmt: Int = 0
) {
    val isNeutral: Boolean
        get() = sLum == 0 && sSat == 0 && sHue == 0 && sAmt == 0 &&
                mLum == 0 && mSat == 0 && mHue == 0 && mAmt == 0 &&
                hLum == 0 && hSat == 0 && hHue == 0 && hAmt == 0

    fun get(zone: Int, param: Int): Int = when (zone * 4 + param) {
        0 -> sLum; 1 -> sSat; 2 -> sHue; 3 -> sAmt
        4 -> mLum; 5 -> mSat; 6 -> mHue; 7 -> mAmt
        8 -> hLum; 9 -> hSat; 10 -> hHue; else -> hAmt
    }

    fun with(zone: Int, param: Int, v: Int): ToneSettings {
        val c = when (param) {
            2 -> ((v % 360) + 360) % 360
            3 -> v.coerceIn(0, 100)
            else -> v.coerceIn(-100, 100)
        }
        return when (zone * 4 + param) {
            0 -> copy(sLum = c); 1 -> copy(sSat = c); 2 -> copy(sHue = c); 3 -> copy(sAmt = c)
            4 -> copy(mLum = c); 5 -> copy(mSat = c); 6 -> copy(mHue = c); 7 -> copy(mAmt = c)
            8 -> copy(hLum = c); 9 -> copy(hSat = c); 10 -> copy(hHue = c); else -> copy(hAmt = c)
        }
    }

    fun resetZone(zone: Int): ToneSettings = when (zone) {
        0 -> copy(sLum = 0, sSat = 0, sHue = 0, sAmt = 0)
        1 -> copy(mLum = 0, mSat = 0, mHue = 0, mAmt = 0)
        else -> copy(hLum = 0, hSat = 0, hHue = 0, hAmt = 0)
    }

    /** 该区是否有可见调整（与重置按钮判定保持一致：只看亮度 / 饱和度 / 色相强度） */
    fun zoneActive(zone: Int): Boolean =
        get(zone, 0) != 0 || get(zone, 1) != 0 || get(zone, 3) > 0

    /** v6：三区 亮度/饱和度/色相/色相强度；兼容读取 v5/v4/v3/v2 */
    fun encode(): String =
        "6,$sLum,$sSat,$sHue,$sAmt,$mLum,$mSat,$mHue,$mAmt,$hLum,$hSat,$hHue,$hAmt"

    companion object {
        private fun expToLum(e: Int): Int {
            val ev = e / 100f * 2.0f
            val g13 = Math.pow(2.0, (ev / 3.0).toDouble()).toFloat()
            val dl = 0.5f * (g13 - 1f)
            return (dl / TONE_LUM_RANGE * 100f).roundToInt().coerceIn(-100, 100)
        }

        private fun normHue(v: Int): Int = ((v % 360) + 360) % 360

        private fun legacyHueAmt(hue: Int): Int {
            if (hue == 0) return 0
            return (kotlin.math.abs(hue).coerceIn(0, 180) * 100 / 180)
        }

        fun decode(s: String?): ToneSettings {
            if (s.isNullOrEmpty()) return ToneSettings()
            val a = s.split(',').mapNotNull { it.trim().toIntOrNull() }
            if (a.size == 13 && a[0] == 6) {
                return ToneSettings(
                    sLum = a[1].coerceIn(-100, 100), sSat = a[2].coerceIn(-100, 100),
                    sHue = normHue(a[3]), sAmt = a[4].coerceIn(0, 100),
                    mLum = a[5].coerceIn(-100, 100), mSat = a[6].coerceIn(-100, 100),
                    mHue = normHue(a[7]), mAmt = a[8].coerceIn(0, 100),
                    hLum = a[9].coerceIn(-100, 100), hSat = a[10].coerceIn(-100, 100),
                    hHue = normHue(a[11]), hAmt = a[12].coerceIn(0, 100)
                )
            }
            // v5/v4/v3/v2：保留亮度/饱和度，旧色相旋转近似映射为目标色相 + 强度
            fun fromLegacy(lum: Int, sat: Int, hue: Int): Triple<Int, Int, Int> =
                Triple(lum.coerceIn(-100, 100), sat.coerceIn(-100, 100), hue)
            if (a.size == 10 && a[0] == 5) {
                val s = fromLegacy(a[1], a[2], a[3])
                val m = fromLegacy(a[4], a[5], a[6])
                val h = fromLegacy(a[7], a[8], a[9])
                return ToneSettings(
                    sLum = s.first, sSat = s.second, sHue = normHue(s.third), sAmt = legacyHueAmt(s.third),
                    mLum = m.first, mSat = m.second, mHue = normHue(m.third), mAmt = legacyHueAmt(m.third),
                    hLum = h.first, hSat = h.second, hHue = normHue(h.third), hAmt = legacyHueAmt(h.third)
                )
            }
            if (a.size == 12 && a[0] == 4) {
                val s = fromLegacy(a[3], a[4], a[5])
                val m = fromLegacy(a[6], a[7], a[8])
                val h = fromLegacy(a[9], a[10], a[11])
                return ToneSettings(
                    sLum = s.first, sSat = s.second, sHue = normHue(s.third), sAmt = legacyHueAmt(s.third),
                    mLum = m.first, mSat = m.second, mHue = normHue(m.third), mAmt = legacyHueAmt(m.third),
                    hLum = h.first, hSat = h.second, hHue = normHue(h.third), hAmt = legacyHueAmt(h.third)
                )
            }
            if (a.size == 11 && a[0] == 3) {
                val s = fromLegacy(a[2], a[3], a[4])
                val m = fromLegacy(a[5], a[6], a[7])
                val h = fromLegacy(a[8], a[9], a[10])
                return ToneSettings(
                    sLum = s.first, sSat = s.second, sHue = normHue(s.third), sAmt = legacyHueAmt(s.third),
                    mLum = m.first, mSat = m.second, mHue = normHue(m.third), mAmt = legacyHueAmt(m.third),
                    hLum = h.first, hSat = h.second, hHue = normHue(h.third), hAmt = legacyHueAmt(h.third)
                )
            }
            if (a.size == 10 && a[0] == 2) {
                val s = fromLegacy(expToLum(a[1]), a[2], a[3])
                val m = fromLegacy(expToLum(a[4]), a[5], a[6])
                val h = fromLegacy(expToLum(a[7]), a[8], a[9])
                return ToneSettings(
                    sLum = s.first, sSat = s.second, sHue = normHue(s.third), sAmt = legacyHueAmt(s.third),
                    mLum = m.first, mSat = m.second, mHue = normHue(m.third), mAmt = legacyHueAmt(m.third),
                    hLum = h.first, hSat = h.second, hHue = normHue(h.third), hAmt = legacyHueAmt(h.third)
                )
            }
            return ToneSettings()
        }
    }
}

/**
 * SDR 统一影调微调：在滤镜结果（或原图）上按三区做亮度 / 饱和度 / 色相。
 *
 * - 三区权重按像素原始明度 L 做平滑重叠分割，权重和恒为 1
 * - 分区亮度：在 OKLab L 上直接加减偏移（±0.18）
 * - 色相轮：圆心为 0（不改色），半径越大影响越大；在 OKLab a/b 平面把原有色彩向量按强度
 *   朝目标色相牵引，同时补少量色度，让中性暗部也能随色轮染色，但不改变亮度与纹理
 * - 饱和度：最后按 (1 + s) 缩放色度，-100 为纯灰（保留明度），+100 为双倍色度
 * - 输出溢出时保持色相、向同明度灰压缩色度，然后做 4×4 Bayer 抖动量化到 sRGB 8bit
 * - 参数全 0 时直接跳过，不参与任何像素运算
 */
object ToneGrading {

    /** 分区亮度 ±100 对应 OKLab L 偏移 ±0.18 */
    private const val LUM_RANGE = TONE_LUM_RANGE
    /** 饱和度 ±100 对应色度缩放 ±1 倍（0 ~ 2 倍） */
    private const val SAT_RANGE = TONE_SAT_RANGE
    /** 色轮满强度时给中性/已有色彩补充的 OKLab 色度量 */
    private const val TINT_ADD = 0.070f

    private val DEC = FloatArray(256) { i ->
        val v = i / 255f
        if (v <= 0.04045f) v / 12.92f else Math.pow(((v + 0.055f) / 1.055f).toDouble(), 2.4).toFloat()
    }
    private val ENC = FloatArray(4097) { i ->
        val v = i / 4096f
        if (v <= 0.0031308f) 12.92f * v else 1.055f * Math.pow(v.toDouble(), 1.0 / 2.4).toFloat() - 0.055f
    }

    private val BAYER4 = floatArrayOf(
        -0.46875f, 0.03125f, -0.34375f, 0.15625f,
        0.28125f, -0.21875f, 0.40625f, -0.09375f,
        -0.28125f, 0.21875f, -0.40625f, 0.09375f,
        0.46875f, -0.03125f, 0.34375f, -0.15625f
    )

    private val parallelThreads = Runtime.getRuntime().availableProcessors().coerceIn(4, 8)
    private val pool = Executors.newFixedThreadPool(parallelThreads)
    private val WORK_W: ThreadLocal<FloatArray> = ThreadLocal.withInitial { FloatArray(3) }

    /** 从 [src] 生成一张新的 sRGB 影调结果；[src] 不会被修改。 */
    fun apply(src: Bitmap, tone: ToneSettings): Bitmap {
        if (tone.isNeutral) {
            return src.copy(Bitmap.Config.ARGB_8888, false).also { it.setHasAlpha(false) }
        }
        val w = src.width
        val h = src.height
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val band = 128
        val px = IntArray(w * band)
        val op = IntArray(w * band)
        val p = Prep(tone)
        var y = 0
        while (y < h) {
            val rows = min(band, h - y)
            src.getPixels(px, 0, w, 0, y, w, rows)
            runParallel(rows) { y0, y1 ->
                val rgb = FloatArray(3)
                for (yy in y0 until y1) {
                    val base = yy * w
                    val ay = y + yy
                    for (x in 0 until w) {
                        op[base + x] = grade(px[base + x], x, ay, p, true, rgb)
                    }
                }
            }
            out.setPixels(op, 0, w, 0, y, w, rows)
            y += rows
        }
        out.setHasAlpha(false)
        return out
    }

    private var previewSrcBuf: IntArray? = null
    private var previewDstBuf: IntArray? = null
    private var previewLutBuf: LongArray? = null

    /**
     * 预览专用：17³ LUT，节点每通道 16bit 精度，原生四面体插值 + 抖动输出。
     * 相比 8bit 三线性可大幅减少平滑渐变上的网格断层；导出仍走精确逐像素路径。
     */
    @Synchronized
    fun applyPreview(src: Bitmap, tone: ToneSettings): Bitmap {
        if (tone.isNeutral) {
            return src.copy(Bitmap.Config.ARGB_8888, false).also { it.setHasAlpha(false) }
        }
        val w = src.width
        val h = src.height
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val p = Prep(tone)
        val lut = previewLutBuf ?: LongArray(LUT_N).also { previewLutBuf = it }
        val coords = LUT_COORD
        runParallel(LUT_G) { r0, r1 ->
            val rgb = FloatArray(3)
            for (ri in r0 until r1) {
                val cr = coords[ri] shl 16
                val rBase = ri * LUT_G2
                for (gi in 0 until LUT_G) {
                    val cg = cr or (coords[gi] shl 8)
                    val gBase = rBase + gi * LUT_G
                    for (bi in 0 until LUT_G) {
                        val argb = (0xFF shl 24) or cg or coords[bi]
                        lut[gBase + bi] = grade16(argb, p, rgb)
                    }
                }
            }
        }
        if (toneLutReady) {
            val need = w * h
            val srcPx = previewSrcBuf?.takeIf { it.size >= need } ?: IntArray(need).also { previewSrcBuf = it }
            val dstPx = previewDstBuf?.takeIf { it.size >= need } ?: IntArray(need).also { previewDstBuf = it }
            src.getPixels(srcPx, 0, w, 0, 0, w, h)
            runParallel(h) { y0, y1 -> applyToneLutNative(srcPx, dstPx, lut, w, h, y0, y1) }
            out.setPixels(dstPx, 0, w, 0, 0, w, h)
        } else {
            // 原生库不可用时退回精确逐像素路径
            val band = 128
            val px = IntArray(w * band)
            val op = IntArray(w * band)
            var y = 0
            while (y < h) {
                val rows = min(band, h - y)
                src.getPixels(px, 0, w, 0, y, w, rows)
                runParallel(rows) { y0, y1 ->
                    val rgb = FloatArray(3)
                    for (yy in y0 until y1) {
                        val basePx = yy * w
                        val ay = y + yy
                        for (x in 0 until w) {
                            op[basePx + x] = grade(px[basePx + x], x, ay, p, true, rgb)
                        }
                    }
                }
                out.setPixels(op, 0, w, 0, y, w, rows)
                y += rows
            }
        }
        out.setHasAlpha(false)
        return out
    }

    /**
     * 影调拖动瓦片专用：源像素已缓存在 IntArray 里，跳过每帧 Bitmap.getPixels 的 50ms+ 拷贝，
     * 直接构建预览 LUT → 原生四面体插值 → 生成新帧位图。
     */
    @Synchronized
    fun applyPreviewFromPixels(srcPx: IntArray, w: Int, h: Int, tone: ToneSettings): Bitmap? {
        if (w <= 0 || h <= 0 || srcPx.size < w * h) return null
        if (tone.isNeutral) {
            return runCatching {
                Bitmap.createBitmap(srcPx, 0, w, w, h, Bitmap.Config.ARGB_8888).also { it.setHasAlpha(false) }
            }.getOrNull()
        }
        val p = Prep(tone)
        val lut = previewLutBuf ?: LongArray(LUT_N).also { previewLutBuf = it }
        val coords = LUT_COORD
        runParallel(LUT_G) { r0, r1 ->
            val rgb = FloatArray(3)
            for (ri in r0 until r1) {
                val cr = coords[ri] shl 16
                val rBase = ri * LUT_G2
                for (gi in 0 until LUT_G) {
                    val cg = cr or (coords[gi] shl 8)
                    val gBase = rBase + gi * LUT_G
                    for (bi in 0 until LUT_G) {
                        val argb = (0xFF shl 24) or cg or coords[bi]
                        lut[gBase + bi] = grade16(argb, p, rgb)
                    }
                }
            }
        }
        val need = w * h
        val dstPx = previewDstBuf?.takeIf { it.size >= need } ?: IntArray(need).also { previewDstBuf = it }
        if (toneLutReady) {
            runParallel(h) { y0, y1 -> applyToneLutNative(srcPx, dstPx, lut, w, h, y0, y1) }
        } else {
            runParallel(h) { y0, y1 ->
                val rgb = FloatArray(3)
                for (y in y0 until y1) {
                    val base = y * w
                    for (x in 0 until w) {
                        dstPx[base + x] = grade(srcPx[base + x], x, y, p, true, rgb)
                    }
                }
            }
        }
        return runCatching {
            Bitmap.createBitmap(dstPx, 0, w, w, h, Bitmap.Config.ARGB_8888).also { it.setHasAlpha(false) }
        }.getOrNull()
    }

    /** 写入复用的 ARGB_8888 输出位图（双缓冲），避免每帧分配 4MB 位图造成 GC 抖动 */
    @Synchronized
    fun applyPreviewFromPixelsInto(srcPx: IntArray, w: Int, h: Int, tone: ToneSettings, dst: Bitmap): Boolean {
        if (dst.isRecycled || dst.width != w || dst.height != h || dst.config != Bitmap.Config.ARGB_8888) return false
        if (w <= 0 || h <= 0 || srcPx.size < w * h) return false
        if (tone.isNeutral) {
            return runCatching {
                dst.setPixels(srcPx, 0, w, 0, 0, w, h)
                dst.setHasAlpha(false)
                true
            }.getOrDefault(false)
        }
        val p = Prep(tone)
        val lut = previewLutBuf ?: LongArray(LUT_N).also { previewLutBuf = it }
        val coords = LUT_COORD
        runParallel(LUT_G) { r0, r1 ->
            val rgb = FloatArray(3)
            for (ri in r0 until r1) {
                val cr = coords[ri] shl 16
                val rBase = ri * LUT_G2
                for (gi in 0 until LUT_G) {
                    val cg = cr or (coords[gi] shl 8)
                    val gBase = rBase + gi * LUT_G
                    for (bi in 0 until LUT_G) {
                        val argb = (0xFF shl 24) or cg or coords[bi]
                        lut[gBase + bi] = grade16(argb, p, rgb)
                    }
                }
            }
        }
        val need = w * h
        val dstPx = previewDstBuf?.takeIf { it.size >= need } ?: IntArray(need).also { previewDstBuf = it }
        if (toneLutReady) {
            runParallel(h) { y0, y1 -> applyToneLutNative(srcPx, dstPx, lut, w, h, y0, y1) }
        } else {
            runParallel(h) { y0, y1 ->
                val rgb = FloatArray(3)
                for (y in y0 until y1) {
                    val base = y * w
                    for (x in 0 until w) {
                        dstPx[base + x] = grade(srcPx[base + x], x, y, p, true, rgb)
                    }
                }
            }
        }
        return runCatching {
            dst.setPixels(dstPx, 0, w, 0, 0, w, h)
            dst.setHasAlpha(false)
            true
        }.getOrDefault(false)
    }

    /** 原地写回（只用于自己新生成的 ARGB_8888 sRGB 位图）；参数全 0 时直接返回。 */
    fun applyInPlace(bmp: Bitmap, tone: ToneSettings) {
        if (tone.isNeutral) return
        val w = bmp.width
        val h = bmp.height
        val band = 128
        val px = IntArray(w * band)
        val p = Prep(tone)
        var y = 0
        while (y < h) {
            val rows = min(band, h - y)
            bmp.getPixels(px, 0, w, 0, y, w, rows)
            runParallel(rows) { y0, y1 ->
                val rgb = FloatArray(3)
                for (yy in y0 until y1) {
                    val base = yy * w
                    val ay = y + yy
                    for (x in 0 until w) {
                        px[base + x] = grade(px[base + x], x, ay, p, true, rgb)
                    }
                }
            }
            bmp.setPixels(px, 0, w, 0, y, w, rows)
            y += rows
        }
    }

    /** 17³ 预览 LUT（约 20KB，可驻留 L1）：4bit 格索引 + 4bit 格内权重 */
    private val LUT_COORD = IntArray(17) { (it * 255f / 16f + 0.5f).toInt().coerceIn(0, 255) }
    private const val LUT_G = 17
    private const val LUT_G2 = 17 * 17
    private const val LUT_N = 17 * 17 * 17

    private class Prep(t: ToneSettings) {
        val lumS = t.sLum / 100f * LUM_RANGE
        val lumM = t.mLum / 100f * LUM_RANGE
        val lumH = t.hLum / 100f * LUM_RANGE
        val satS = t.sSat / 100f
        val satM = t.mSat / 100f
        val satH = t.hSat / 100f
        val tintAS: Float; val tintBS: Float
        val tintAM: Float; val tintBM: Float
        val tintAH: Float; val tintBH: Float

        init {
            val s = hueUnit(t.sHue); val sa = t.sAmt / 100f
            val m = hueUnit(t.mHue); val ma = t.mAmt / 100f
            val h = hueUnit(t.hHue); val ha = t.hAmt / 100f
            tintAS = s.first * sa; tintBS = s.second * sa
            tintAM = m.first * ma; tintBM = m.second * ma
            tintAH = h.first * ha; tintBH = h.second * ha
        }
    }

    /** 色轮角度（HSV 色相，红 0° 在顶部顺时针）→ OKLab a/b 平面上的单位方向 */
    private fun hueUnit(hue: Int): Pair<Float, Float> {
        val c = android.graphics.Color.HSVToColor(floatArrayOf(hue.coerceIn(0, 359).toFloat(), 0.90f, 1f))
        val lr = DEC[(c ushr 16) and 255]
        val lg = DEC[(c ushr 8) and 255]
        val lb = DEC[c and 255]
        val l0 = 0.4122214708f * lr + 0.5363325363f * lg + 0.0514459929f * lb
        val m0 = 0.2119034982f * lr + 0.6806995451f * lg + 0.1073969566f * lb
        val s0 = 0.0883024619f * lr + 0.2817188376f * lg + 0.6299787005f * lb
        val l_ = cbrt(l0); val m_ = cbrt(m0); val s_ = cbrt(s0)
        val a = 1.9779984951f * l_ - 2.4285922050f * m_ + 0.4505937099f * s_
        val b = 0.0259040371f * l_ + 0.7827717662f * m_ - 0.8086757660f * s_
        val len = sqrt(a * a + b * b)
        return if (len > 0.0001f) Pair(a / len, b / len) else Pair(0f, 0f)
    }

    /**
     * 三区权重：C2 连续的 smootherstep 宽过渡，权重和恒为 1。
     * 阴影 / 中间调 / 高光没有硬分界线，避免平滑渐变上出现色彩断层。
     */
    private fun smoothZoneWeights(L: Float, w: FloatArray) {
        val t1 = smootherstep(0.30f, 0.46f, L)
        val t2 = smootherstep(0.60f, 0.76f, L)
        w[0] = 1f - t1
        w[1] = t1 * (1f - t2)
        w[2] = t1 * t2
    }

    /** 线性 sRGB 色度溢色压缩：保持亮度、连续压缩色度，避免硬裁切造成色相跳变 */
    private fun compressGamut(rgb: FloatArray, clipHigh: Boolean) {
        var rr = rgb[0]; var gg = rgb[1]; var bb = rgb[2]
        val Y = 0.2126729f * rr + 0.7151522f * gg + 0.0721750f * bb
        if (Y > 1e-6f) {
            var k = 1f
            if (rr < 0f) k = min(k, Y / (Y - rr))
            if (gg < 0f) k = min(k, Y / (Y - gg))
            if (bb < 0f) k = min(k, Y / (Y - bb))
            if (k < 1f) {
                rr = Y + (rr - Y) * k
                gg = Y + (gg - Y) * k
                bb = Y + (bb - Y) * k
            }
            if (clipHigh && Y < 1f) {
                var kh = 1f
                if (rr > 1f) kh = min(kh, (1f - Y) / (rr - Y))
                if (gg > 1f) kh = min(kh, (1f - Y) / (gg - Y))
                if (bb > 1f) kh = min(kh, (1f - Y) / (bb - Y))
                if (kh < 1f) {
                    rr = Y + (rr - Y) * kh
                    gg = Y + (gg - Y) * kh
                    bb = Y + (bb - Y) * kh
                }
            }
        } else {
            if (rr < 0f) rr = 0f
            if (gg < 0f) gg = 0f
            if (bb < 0f) bb = 0f
        }
        rgb[0] = rr; rgb[1] = gg; rgb[2] = bb
    }

    /** 单像素 sRGB → OKLab → 三区调色 → 线性 sRGB；返回 false 表示像素未变化。 */
    private fun gradeToLinear(argb: Int, p: Prep, rgb: FloatArray): Boolean {
        val sr = ((argb ushr 16) and 255)
        val sg = ((argb ushr 8) and 255)
        val sb = (argb and 255)
        val black = sr == 0 && sg == 0 && sb == 0
        val lr = DEC[sr]; val lg = DEC[sg]; val lb = DEC[sb]

        val l0 = 0.4122214708f * lr + 0.5363325363f * lg + 0.0514459929f * lb
        val m0 = 0.2119034982f * lr + 0.6806995451f * lg + 0.1073969566f * lb
        val s0 = 0.0883024619f * lr + 0.2817188376f * lg + 0.6299787005f * lb
        val l_ = cbrt(l0); val m_ = cbrt(m0); val s_ = cbrt(s0)
        val L = 0.2104542553f * l_ + 0.7936177850f * m_ - 0.0040720468f * s_
        val a = 1.9779984951f * l_ - 2.4285922050f * m_ + 0.4505937099f * s_
        val b = 0.0259040371f * l_ + 0.7827717662f * m_ - 0.8086757660f * s_

        val w = WORK_W.get()!!
        smoothZoneWeights(L, w)
        val wS = w[0]; val wM = w[1]; val wH = w[2]
        val lum = wS * p.lumS + wM * p.lumM + wH * p.lumH
        val sat = wS * p.satS + wM * p.satM + wH * p.satH
        val tintA = wS * p.tintAS + wM * p.tintAM + wH * p.tintAH
        val tintB = wS * p.tintBS + wM * p.tintBM + wH * p.tintBH

        if (abs(lum) < 0.0001f && abs(sat) < 0.0001f && abs(tintA) < 0.0004f && abs(tintB) < 0.0004f) {
            return false
        }
        if (black && abs(lum) < 0.0001f) return false

        var L2 = L
        var a2 = a
        var b2 = b
        if (abs(lum) > 0.0001f) {
            L2 += lum
            if (L2 < 0f) L2 = 0f
            // 高光软肩：避免亮度 + 时在 L=1 处硬截断形成亮部断层
            if (L2 > 0.985f) {
                L2 = 0.985f + 0.015f * (1f - exp(-(L2 - 0.985f) / 0.015f))
            }
        }
        // 色轮着色：向左下/右下加法染色（DaVinci 色轮思路），不完全覆盖原有色彩
        if (abs(tintA) > 0.0004f || abs(tintB) > 0.0004f) {
            a2 += tintA * TINT_ADD
            b2 += tintB * TINT_ADD
        }
        if (abs(sat) > 0.0001f) {
            val satFactor = (1f + sat * SAT_RANGE).coerceAtLeast(0f)
            a2 *= satFactor
            b2 *= satFactor
        }
        if (L2 == L && a2 == a && b2 == b) return false

        val ll = L2 + 0.3963377774f * a2 + 0.2158037573f * b2
        val mm = L2 - 0.1055613458f * a2 - 0.0638541728f * b2
        val ss = L2 - 0.0894841775f * a2 - 1.2914855480f * b2
        val l3 = ll * ll * ll; val m3 = mm * mm * mm; val s3 = ss * ss * ss
        rgb[0] = 4.0767416621f * l3 - 3.3077115913f * m3 + 0.2309699292f * s3
        rgb[1] = -1.2684380046f * l3 + 2.6097574011f * m3 - 0.3413193965f * s3
        rgb[2] = -0.0041960863f * l3 - 0.7034186147f * m3 + 1.7076147010f * s3
        compressGamut(rgb, clipHigh = true)
        return true
    }

    private fun grade(argb: Int, x: Int, y: Int, p: Prep, dither: Boolean, rgb: FloatArray): Int {
        if (!gradeToLinear(argb, p, rgb)) return argb
        val rr = rgb[0].coerceIn(0f, 1f)
        val gg = rgb[1].coerceIn(0f, 1f)
        val bb = rgb[2].coerceIn(0f, 1f)
        val d = if (dither) BAYER4[(y and 3) * 4 + (x and 3)] else 0f
        val or = (enc(rr) * 255f + 0.5f + d).toInt().coerceIn(0, 255)
        val og = (enc(gg) * 255f + 0.5f + d).toInt().coerceIn(0, 255)
        val ob = (enc(bb) * 255f + 0.5f + d).toInt().coerceIn(0, 255)
        return (0xFF shl 24) or (or shl 16) or (og shl 8) or ob
    }

    /** 16bit 每通道打包的 LUT 节点（RGB 各占 16bit），供原生四面体插值使用 */
    private fun grade16(argb: Int, p: Prep, rgb: FloatArray): Long {
        if (!gradeToLinear(argb, p, rgb)) {
            val sr = (argb ushr 16) and 255
            val sg = (argb ushr 8) and 255
            val sb = argb and 255
            return ((sr * 257).toLong() shl 32) or ((sg * 257).toLong() shl 16) or (sb * 257).toLong()
        }
        val r = (enc(rgb[0].coerceIn(0f, 1f)) * 65535f + 0.5f).toInt().coerceIn(0, 65535)
        val g = (enc(rgb[1].coerceIn(0f, 1f)) * 65535f + 0.5f).toInt().coerceIn(0, 65535)
        val b = (enc(rgb[2].coerceIn(0f, 1f)) * 65535f + 0.5f).toInt().coerceIn(0, 65535)
        return (r.toLong() shl 32) or (g.toLong() shl 16) or b.toLong()
    }

    private fun smootherstep(e0: Float, e1: Float, x: Float): Float {
        val t = ((x - e0) / (e1 - e0)).coerceIn(0f, 1f)
        return t * t * t * (t * (t * 6f - 15f) + 10f)
    }

    private fun smooth01(e0: Float, e1: Float, x: Float): Float {
        val t = ((x - e0) / (e1 - e0)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    private fun enc(v: Float): Float {
        val f = v * 4096f
        val i = f.toInt().coerceIn(0, 4095)
        val t = f - i
        return ENC[i] + (ENC[i + 1] - ENC[i]) * t
    }

    /** 立方根查找表：3 个指数余数 × 129 个尾数分段，段内线性插值，误差 < 2e-6，避免逐像素除法 */
    private val CBRT_TAB = FloatArray(3 * 129) { i ->
        val rem = i / 129
        val seg = i % 129
        val z = (1f + seg / 128f) * (1 shl rem)
        Math.cbrt(z.toDouble()).toFloat()
    }

    private fun cbrt(x: Float): Float {
        if (x <= 0f) return 0f
        val bits = java.lang.Float.floatToRawIntBits(x)
        val e = ((bits ushr 23) and 0xFF) - 127
        var rem = e % 3
        if (rem < 0) rem += 3
        val q = (e - rem) / 3
        val m = bits and 0x7FFFFF
        val seg = m ushr 16
        val frac = (m and 0xFFFF) * (1f / 65536f)
        val base = rem * 129 + seg
        val v0 = CBRT_TAB[base]
        val r = v0 + (CBRT_TAB[base + 1] - v0) * frac
        return r * java.lang.Float.intBitsToFloat((q + 127) shl 23)
    }

    private inline fun runParallel(h: Int, crossinline block: (Int, Int) -> Unit) {
        val threads = parallelThreads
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

    // ------------------------------------------------------------ HDR 线性域影调

    /** Ultra HDR 增益图规范要求的偏移量（1/64） */
    private const val HDR_OFFSET = 0.015625f
    /** SDR 底图的高光肩部：亮部线性值高于该点后平滑压到 1.0，额外亮度交给增益图还原 */
    private const val HDR_KNEE = 0.90f

    // ------------------------------------------------------------ 纯 HDR 三路（与 SDR 链路完全独立）
    /** 亮度滑杆 ±100 对应的曝光档位范围（±2 EV，线性乘法，HDR 高光同样按比例生效） */
    private const val HDR_LUM_EV = 2.0f
    /** 纯 HDR 分区（以 SDR 白 = 0 EV 为锚点的曝光档位）：阴影 / 中间调 / 高光 */
    private const val HDR_SHADOW_EV0 = -4.5f
    private const val HDR_SHADOW_EV1 = -2.6f
    private const val HDR_HIGH_EV0 = -1.5f
    private const val HDR_HIGH_EV1 = -0.35f

    /** 纯 HDR 三路参数准备：亮度按曝光档位，染色/饱和度保持轮盘手感 */
    private class HdrPrep(t: ToneSettings) {
        val lumS = t.sLum / 100f * HDR_LUM_EV
        val lumM = t.mLum / 100f * HDR_LUM_EV
        val lumH = t.hLum / 100f * HDR_LUM_EV
        val satS = t.sSat / 100f
        val satM = t.mSat / 100f
        val satH = t.hSat / 100f
        val tintAS: Float; val tintBS: Float
        val tintAM: Float; val tintBM: Float
        val tintAH: Float; val tintBH: Float

        init {
            val s = hueUnit(t.sHue); val sa = t.sAmt / 100f
            val m = hueUnit(t.mHue); val ma = t.mAmt / 100f
            val h = hueUnit(t.hHue); val ha = t.hAmt / 100f
            tintAS = s.first * sa; tintBS = s.second * sa
            tintAM = m.first * ma; tintBM = m.second * ma
            tintAH = h.first * ha; tintBH = h.second * ha
        }
    }

    /**
     * 纯 HDR 三区权重：用线性亮度（1.0 = SDR 白）的曝光档位划分，
     * 让 >1.0 的 HDR 扩展高光真正落在高光区，而不是复用 SDR 的 0~1 感知阈值。
     * 阴影：< -4.5 EV 满权重，-2.6 EV 淡出；高光：-1.5 EV 开始进入，-0.35 EV 起满权重。
     */
    private fun smoothHdrZoneWeights(Y: Float, w: FloatArray) {
        if (Y <= 1e-7f) {
            w[0] = 1f; w[1] = 0f; w[2] = 0f
            return
        }
        val ev = kotlin.math.log2(Y.toDouble()).toFloat()
        val t1 = smootherstep(HDR_SHADOW_EV0, HDR_SHADOW_EV1, ev)
        val t2 = smootherstep(HDR_HIGH_EV0, HDR_HIGH_EV1, ev)
        w[0] = 1f - t1
        w[1] = t1 * (1f - t2)
        w[2] = t1 * t2
    }

    class HdrExport(val base: Bitmap, val gain: Bitmap, val gainMaxLog: Float)

    private fun cbrtSigned(x: Float): Float = if (x < 0f) -cbrt(-x) else cbrt(x)

    /**
     * 纯 HDR 三路调色（与 SDR 的 OKLab 0~1 链路完全分开）：
     * 线性 RGB（源色域，1.0 = SDR 白，允许 >1）→ 曝光域分区 →
     * 分区曝光增益（线性乘法，HDR 高光同步缩放）→ OKLab 饱和度/染色（随亮度等比放大）→ 线性 sRGB。
     * 不做 SDR 高光肩部截断，保留 >1 的 HDR 高光。
     */
    private fun gradeHdrLinearPixel(lr: Float, lg: Float, lb: Float, gamut: Int, p: HdrPrep, out: FloatArray) {
        val X: Float; val Y: Float; val Z: Float
        when (gamut) {
            FujiLuts.GAMUT_F -> {
                X = 0.6369580f * lr + 0.1446169f * lg + 0.1688809f * lb
                Y = 0.2627002f * lr + 0.6779981f * lg + 0.0593017f * lb
                Z = 0.0280727f * lg + 1.0609851f * lb
            }
            FujiLuts.GAMUT_P3 -> {
                X = 0.4865709f * lr + 0.2656677f * lg + 0.1982173f * lb
                Y = 0.2289746f * lr + 0.6917385f * lg + 0.0792869f * lb
                Z = 0.0451134f * lg + 1.0439444f * lb
            }
            else -> {
                X = 0.4124564f * lr + 0.3575761f * lg + 0.1804375f * lb
                Y = 0.2126729f * lr + 0.7151522f * lg + 0.0721750f * lb
                Z = 0.0193339f * lr + 0.1191920f * lg + 0.9503041f * lb
            }
        }
        if (Y <= 1e-7f) { out[0] = 0f; out[1] = 0f; out[2] = 0f; return }

        val w = WORK_W.get()!!
        smoothHdrZoneWeights(Y, w)
        val wS = w[0]; val wM = w[1]; val wH = w[2]
        val lumEv = wS * p.lumS + wM * p.lumM + wH * p.lumH
        val sat = wS * p.satS + wM * p.satM + wH * p.satH
        val tintA = wS * p.tintAS + wM * p.tintAM + wH * p.tintAH
        val tintB = wS * p.tintBS + wM * p.tintBM + wH * p.tintBH

        // 亮度：分区曝光增益直接乘在线性光上，HDR 扩展高光按同一比例一起动，不压回 1.0
        val gain = if (abs(lumEv) > 0.0001f) Math.pow(2.0, lumEv.toDouble()).toFloat() else 1f
        val Xg = X * gain; val Yg = Y * gain; val Zg = Z * gain

        val l0 = 0.8190224379967030f * Xg + 0.3619062600528904f * Yg - 0.1288737815209879f * Zg
        val m0 = 0.0329836539323885f * Xg + 0.9292868615863434f * Yg + 0.0361446663506424f * Zg
        val s0 = 0.0481771893596242f * Xg + 0.2642395317522730f * Yg + 0.6335478284694309f * Zg
        val l_ = cbrtSigned(l0); val m_ = cbrtSigned(m0); val s_ = cbrtSigned(s0)
        val L = 0.2104542553f * l_ + 0.7936177850f * m_ - 0.0040720468f * s_
        var a2 = 1.9779984951f * l_ - 2.4285922050f * m_ + 0.4505937099f * s_
        var b2 = 0.0259040371f * l_ + 0.7827717662f * m_ - 0.8086757660f * s_

        if (abs(sat) > 0.0001f) {
            val satFactor = (1f + sat * SAT_RANGE).coerceAtLeast(0f)
            a2 *= satFactor
            b2 *= satFactor
        }
        if (abs(tintA) > 0.0004f || abs(tintB) > 0.0004f) {
            // 染色量随亮度等比放大：HDR 高光 L 可达 2~3，固定 0.07 会被大亮度稀释到几乎看不见
            val k = TINT_ADD * max(1f, L)
            a2 += tintA * k
            b2 += tintB * k
        }

        val ll = L + 0.3963377774f * a2 + 0.2158037573f * b2
        val mm = L - 0.1055613458f * a2 - 0.0638541728f * b2
        val ss = L - 0.0894841775f * a2 - 1.2914855480f * b2
        val l3 = ll * ll * ll; val m3 = mm * mm * mm; val s3 = ss * ss * ss
        out[0] = 4.0767416621f * l3 - 3.3077115913f * m3 + 0.2309699292f * s3
        out[1] = -1.2684380046f * l3 + 2.6097574011f * m3 - 0.3413193965f * s3
        out[2] = -0.0041960863f * l3 - 0.7034186147f * m3 + 1.7076147010f * s3
        // 只压负色域，不裁高光：保留 HDR 扩展高光
        compressGamut(out, clipHigh = false)
    }

    private fun toneMapLum(y: Float): Float {
        if (y <= HDR_KNEE) return y.coerceAtLeast(0f)
        val d = (y - HDR_KNEE) / (1f - HDR_KNEE)
        return HDR_KNEE + (1f - HDR_KNEE) * (1f - kotlin.math.exp(-d))
    }

    /** 线性 sRGB HDR → SDR 8bit 像素 + 对数增益（*4096 存整数） */
    private fun hdrBasePixel(r: Float, g: Float, b: Float, x: Int, y: Int, out: IntArray) {
        val Y = 0.2126729f * r + 0.7151522f * g + 0.0721750f * b
        if (Y <= 1e-6f) {
            out[0] = 0xFF000000.toInt()
            out[1] = 0
            return
        }
        val Yb = toneMapLum(Y)
        // 底图必须保留 HDR 的色度：Ultra HDR 的增益图只有一个标量通道，重建时三个通道乘同一个增益，
        // 所以底图一旦在亮部被“往白里洗”，增益图再把亮度拉回来也补不回颜色。
        // 这里不做朝 Yb 的去饱和压缩，而是整体等比缩小，让最亮通道落在 1.0 以内：
        // 色相/饱和度比例原样留在底图里，缺少的亮度交给增益图还原。
        val peakCh = max(r, max(g, b))
        val sc = min(Yb / Y, if (peakCh > 1e-6f) 1f / peakCh else 1f)
        val br = (r * sc).coerceIn(0f, 1f)
        val bg = (g * sc).coerceIn(0f, 1f)
        val bb = (b * sc).coerceIn(0f, 1f)
        val Ys = 0.2126729f * br + 0.7151522f * bg + 0.0721750f * bb
        val ratio = (Y + HDR_OFFSET) / (Ys + HDR_OFFSET)
        val logGain = kotlin.math.log2(ratio.toDouble()).toFloat().coerceAtLeast(0f)
        val d = BAYER4[(y and 3) * 4 + (x and 3)] + 0.5f
        val or = (enc(br) * 255f + 0.5f + d).toInt().coerceIn(0, 255)
        val og = (enc(bg) * 255f + 0.5f + d).toInt().coerceIn(0, 255)
        val ob = (enc(bb) * 255f + 0.5f + d).toInt().coerceIn(0, 255)
        out[0] = (0xFF shl 24) or (or shl 16) or (og shl 8) or ob
        out[1] = (logGain * 4096f).roundToInt().coerceIn(0, 32767)
    }

    /**
     * 预览专用白点：取线性母版亮度的 99.5 分位，夹在 1.02~8。
     * 导出仍按 Ultra HDR 底图+增益图分离，不受这里影响。
     */
    private fun previewWhitePoint(lin: FujiLuts.LinearImage): Float {
        val total = lin.w * lin.h
        if (total <= 0) return 1f
        val step = max(1, total / 8192)
        val cap = (total + step - 1) / step
        val ys = FloatArray(cap)
        var n = 0
        var i = 0
        while (i < total && n < cap) {
            val p = i * 3
            val y = 0.2126729f * lin.rgb[p] + 0.7151522f * lin.rgb[p + 1] + 0.0721750f * lin.rgb[p + 2]
            ys[n++] = if (y.isFinite()) y.coerceAtLeast(0f) else 0f
            i += step
        }
        if (n == 0) return 1f
        java.util.Arrays.sort(ys, 0, n)
        val idx = ((n - 1) * 0.995f).toInt().coerceIn(0, n - 1)
        return ys[idx].coerceIn(1.02f, 8f)
    }

    /**
     * 实时预览的 HDR→SDR 高光映射：在 0.72 以上做斜率连续的软肩，把 0.72~白点铺满到 1.0，
     * 避免直接套用“底图留给增益图”的 0.9→1.0 压缩导致高光细节被挤成一片白。
     */
    private fun previewToneLum(y: Float, white: Float): Float {
        if (y <= 0f) return 0f
        val k = 0.72f
        if (white <= k + 0.06f) return y.coerceAtMost(1f)
        if (y <= k) return y
        val d = y - k
        val dmax = white - k
        val c = (1f - k) * dmax / (white - 1f)
        val v = (d / (d + c)) / (dmax / (dmax + c))
        return (k + (1f - k) * v).coerceIn(0f, 1f)
    }

    private fun previewPixel(r: Float, g: Float, b: Float, x: Int, y: Int, white: Float): Int {
        val Y = 0.2126729f * r + 0.7151522f * g + 0.0721750f * b
        if (Y <= 1e-6f) return 0xFF000000.toInt()
        val Yd = previewToneLum(Y, white)
        if (Yd <= 1e-6f) return 0xFF000000.toInt()
        val sc = Yd / Y
        var br = r * sc; var bg = g * sc; var bb = b * sc
        val mx = max(br, max(bg, bb))
        if (mx > 1f && mx > Yd) {
            val k = ((1f - Yd) / (mx - Yd)).coerceIn(0f, 1f)
            br = Yd + (br - Yd) * k
            bg = Yd + (bg - Yd) * k
            bb = Yd + (bb - Yd) * k
        }
        br = br.coerceIn(0f, 1f); bg = bg.coerceIn(0f, 1f); bb = bb.coerceIn(0f, 1f)
        val d = BAYER4[(y and 3) * 4 + (x and 3)] + 0.5f
        val or = (enc(br) * 255f + 0.5f + d).toInt().coerceIn(0, 255)
        val og = (enc(bg) * 255f + 0.5f + d).toInt().coerceIn(0, 255)
        val ob = (enc(bb) * 255f + 0.5f + d).toInt().coerceIn(0, 255)
        return (0xFF shl 24) or (or shl 16) or (og shl 8) or ob
    }

    /** 预览：线性母版（FloatArray）→ 保留高光层次 SDR 底图；导出仍走 HDR 底图+增益图 */
    fun applyLinearPreview(lin: FujiLuts.LinearImage, tone: ToneSettings): Bitmap? {
        val w = lin.w
        val h = lin.h
        if (w <= 0 || h <= 0) return null
        val src = lin.rgb
        val out = IntArray(w * h)
        val white = previewWhitePoint(lin)
        val p = HdrPrep(tone)
        runParallel(h) { y0, y1 ->
            val tmp = FloatArray(3)
            for (y in y0 until y1) {
                val row = y * w
                for (x in 0 until w) {
                    val pi = (row + x) * 3
                    gradeHdrLinearPixel(src[pi], src[pi + 1], src[pi + 2], lin.gamut, p, tmp)
                    out[row + x] = previewPixel(tmp[0], tmp[1], tmp[2], x, y, white)
                }
            }
        }
        return runCatching {
            Bitmap.createBitmap(out, w, h, Bitmap.Config.ARGB_8888).apply { setHasAlpha(false) }
        }.getOrNull()
    }

    /**
     * 预览（True HDR）：线性母版（FloatArray）→ RGBA_F16 线性扩展 sRGB。
     * 不做 SDR 软肩映射，保留 >1.0 的线性高光，交给系统 HDR 显示通道上屏。
     */
    fun applyLinearPreviewHdr(lin: FujiLuts.LinearImage, tone: ToneSettings): Bitmap? {
        val w = lin.w
        val h = lin.h
        if (w <= 0 || h <= 0) return null
        val src = lin.rgb
        val cnt = w * h
        val buf = java.nio.ByteBuffer.allocateDirect(cnt * 8).order(java.nio.ByteOrder.nativeOrder())
        val sb = buf.asShortBuffer()
        val alpha = android.util.Half.toHalf(1f)
        val p = HdrPrep(tone)
        runParallel(h) { y0, y1 ->
            val tmp = FloatArray(3)
            for (y in y0 until y1) {
                val row = y * w
                for (x in 0 until w) {
                    val pi = (row + x) * 3
                    gradeHdrLinearPixel(src[pi], src[pi + 1], src[pi + 2], lin.gamut, p, tmp)
                    val oi = (row + x) * 4
                    sb.put(oi, android.util.Half.toHalf(tmp[0]))
                    sb.put(oi + 1, android.util.Half.toHalf(tmp[1]))
                    sb.put(oi + 2, android.util.Half.toHalf(tmp[2]))
                    sb.put(oi + 3, alpha)
                }
            }
        }
        return runCatching {
            val cs = android.graphics.ColorSpace.get(android.graphics.ColorSpace.Named.LINEAR_EXTENDED_SRGB)
            Bitmap.createBitmap(w, h, Bitmap.Config.RGBA_F16, false, cs).apply {
                copyPixelsFromBuffer(buf)
            }
        }.getOrNull()
    }

    private fun hdrBandRows(sw: Int): Int =
        (((16 * 1024 * 1024) / max(1, sw * 8)) / 4 * 4).coerceIn(4, 1024)

    /**
     * 导出核心：按条带读取容器方向的 RGBA_F16 线性像素，按 [rot]/[mirror] 直接写入正立坐标的
     * SDR 底图与 1/4 增益图。单条带约 16MB，不再保留整图 F16（4672×7008 约 262MB）或第二份拷贝，
     * 避免 512MB 堆上限下 OOM。
     */
    private fun exportHdrCore(
        sw: Int, sh: Int, rot: Int, mirror: Int, gamut: Int, tone: ToneSettings,
        cancelled: () -> Boolean = { false },
        onProgress: (Float) -> Unit = {},
        readBand: (sy: Int, rows: Int) -> java.nio.ShortBuffer?
    ): HdrExport? {
        val r = ((rot % 4) + 4) % 4
        val odd = r == 1 || r == 3
        val dw = if (odd) sh else sw
        val dh = if (odd) sw else sh
        val base = runCatching { Bitmap.createBitmap(dw, dh, Bitmap.Config.ARGB_8888) }.getOrNull()
            ?: return null
        val gw = max(1, (dw + 3) / 4)
        val gh = max(1, (dh + 3) / 4)
        val gainSum = FloatArray(gw * gh)
        val maxQ = java.util.concurrent.atomic.AtomicInteger(0)
        val bandRows = hdrBandRows(sw)
        val p = HdrPrep(tone)
        val mrn = if (mirror == 1) sw - 1 else -1   // mirror==1 时镜像 x；-1 表示不镜像
        var sy = 0
        var failed = false
        while (sy < sh && !failed && !cancelled()) {
            val rows = min(bandRows, sh - sy)
            val sb = readBand(sy, rows)
            if (sb == null) {
                failed = true
                break
            }
            val vertical = odd
            val stripW = if (vertical) rows else dw
            val stripH = if (vertical) dh else rows
            val strip = IntArray(stripW * stripH)
            val dstX = if (!vertical) 0 else when (r) {
                1 -> sy
                3 -> sh - sy - rows
                else -> 0
            }
            val dstY = if (vertical) 0 else when (r) {
                2 -> sh - sy - rows
                else -> sy
            }
            fun processRows(dy0: Int, dy1: Int) {
                // 每条线程各自的工作数组：共享会在分段边界产生竞态花屏（竖图导出沿列出现噪点线）
                val tmp = FloatArray(3)
                val o = IntArray(2)
                var localMax = 0
                for (dy in dy0 until dy1) {
                    if ((dy and 63) == 0 && cancelled()) return
                    val yAbs = sy + dy
                    val rowPix = dy * sw
                    for (sx in 0 until sw) {
                        val pi = (rowPix + sx) * 4
                        val lr = android.util.Half.toFloat(sb.get(pi))
                        val lg = android.util.Half.toFloat(sb.get(pi + 1))
                        val lb = android.util.Half.toFloat(sb.get(pi + 2))
                        gradeHdrLinearPixel(lr, lg, lb, gamut, p, tmp)
                        val mx = if (mrn >= 0) sw - 1 - sx else sx
                        val ux: Int; val uy: Int
                        when (r) {
                            1 -> { ux = yAbs; uy = sw - 1 - mx }
                            2 -> { ux = sw - 1 - mx; uy = sh - 1 - yAbs }
                            3 -> { ux = sh - 1 - yAbs; uy = mx }
                            else -> { ux = mx; uy = yAbs }
                        }
                        hdrBasePixel(tmp[0], tmp[1], tmp[2], ux, uy, o)
                        if (vertical) {
                            strip[uy * rows + (ux - dstX)] = o[0]
                        } else {
                            strip[(uy - dstY) * dw + ux] = o[0]
                        }
                        val q = o[1]
                        gainSum[(uy ushr 2) * gw + (ux ushr 2)] += q
                        if (q > localMax) localMax = q
                    }
                }
                if (localMax > 0) maxQ.accumulateAndGet(localMax) { a, b -> if (a > b) a else b }
            }
            // 按 4 行一组切给 4 条线程：不同线程不会写同一个 4×4 增益格，无需加锁
            val groups = (rows + 3) / 4
            // 高度是 4 的倍数（相机整图都满足）才分线程：此时源行 4 行组与正立 4×4 增益格对齐，
            // 不同线程不会写同一个增益格；不满足时单线程跑，保证结果无竞争。
            val chunks = if (sh % 4 == 0) min(4, groups) else 1
            val per = (groups + chunks - 1) / chunks
            if (chunks <= 1) {
                processRows(0, rows)
            } else {
                val latch = CountDownLatch(chunks)
                for (t in 0 until chunks) {
                    val dy0 = t * per * 4
                    val dy1 = min(rows, (t + 1) * per * 4)
                    pool.execute {
                        try {
                            if (dy0 < dy1) processRows(dy0, dy1)
                        } finally {
                            latch.countDown()
                        }
                    }
                }
                latch.await()
            }
            base.setPixels(strip, 0, stripW, dstX, dstY, stripW, stripH)
            sy += rows
            if (sh > 0) onProgress(sy.toFloat() / sh.toFloat())
        }
        if (failed || cancelled()) {
            base.takeIf { !it.isRecycled }?.recycle()
            return null
        }
        var maxLog = maxQ.get() / 4096f
        maxLog = if (maxLog < 0.01f) 0.01f else kotlin.math.ceil(maxLog * 100f) / 100f
        val gp = IntArray(gw * gh)
        val inv = 255f / (maxLog * 4096f)
        for (gy in 0 until gh) {
            val sy0 = gy * 4
            val sy1 = min(dh, sy0 + 4)
            for (gx in 0 until gw) {
                val sx0 = gx * 4
                val sx1 = min(dw, sx0 + 4)
                val cnt = (sy1 - sy0) * (sx1 - sx0)
                val gd = BAYER4[(gy and 3) * 4 + (gx and 3)]
                val avg = if (cnt > 0) gainSum[gy * gw + gx] / cnt else 0f
                val v = (avg * inv + 0.5f + gd).toInt().coerceIn(0, 255)
                gp[gy * gw + gx] = (0xFF shl 24) or (v shl 16) or (v shl 8) or v
            }
        }
        val gain = Bitmap.createBitmap(gp, gw, gh, Bitmap.Config.ARGB_8888).apply { setHasAlpha(false) }
        return HdrExport(base, gain, maxLog)
    }

    /**
     * 整图 HLG/PQ HDR 导出：用现有 native [HeifNative.decodeRegion] 按条带解出容器方向的 F16，
     * 不需要新的 JNI 符号（原生 .so 是预编译的），峰值内存只有一个条带 F16 + SDR 底图。
     */
    fun exportHdrFromHeif(context: android.content.Context, uri: android.net.Uri,
                          gamut: Int, tone: ToneSettings,
                          cancelled: () -> Boolean = { false },
                          onProgress: (Float) -> Unit = {}): HdrExport? {
        val raw = runCatching { com.heifviewer.HeifLoader.probeOf(context, uri) }.getOrNull() ?: return null
        val sw = raw[0]
        val sh = raw[1]
        if (sw <= 0 || sh <= 0) return null
        val rot = if (raw.size > 8) raw[8] else 0
        val mirror = if (raw.size > 9) raw[9] else 0
        val peak = if (raw.size > 5 && raw[5] == 16) 49.26f else 4.926f
        val pfd = com.heifviewer.HeifLoader.openFd(context, uri) ?: return null
        return pfd.use { fd ->
            val bandRows = hdrBandRows(sw)
            val buf = java.nio.ByteBuffer.allocateDirect(sw * bandRows * 8)
                .order(java.nio.ByteOrder.nativeOrder())
            val cs = android.graphics.ColorSpace.get(android.graphics.ColorSpace.Named.LINEAR_EXTENDED_SRGB)
            exportHdrCore(sw, sh, rot, mirror, gamut, tone, cancelled, onProgress) { sy, rows ->
                val band = runCatching {
                    Bitmap.createBitmap(sw, rows, Bitmap.Config.RGBA_F16, false, cs)
                }.getOrNull() ?: return@exportHdrCore null
                val ret = com.heifviewer.HeifNative.decodeRegion(
                    fd.fd, band, 0, sy, sw, rows, true, peak, null, 2, true
                )
                if (ret != 0) {
                    band.takeIf { !it.isRecycled }?.recycle()
                    return@exportHdrCore null
                }
                buf.clear()
                val copied = runCatching { band.copyPixelsToBuffer(buf) }.isSuccess
                band.takeIf { !it.isRecycled }?.recycle()
                if (!copied) return@exportHdrCore null
                buf.rewind()
                buf.asShortBuffer()
            }
        }
    }

    /**
     * 已有 RGBA_F16 线性图（裁剪 / 增益图 HDR）→ SDR 底图 + 1/4 增益图。
     * 整图 HLG 导出请走 [exportHdrFromHeif] 的条带解码路径。
     */
    fun exportHdr(f16: Bitmap, gamut: Int, tone: ToneSettings,
                  rot: Int = 0, mirror: Int = 0,
                  cancelled: () -> Boolean = { false },
                  onProgress: (Float) -> Unit = {}): HdrExport? {
        if (f16.config != Bitmap.Config.RGBA_F16) return null
        val sw = f16.width
        val sh = f16.height
        if (sw <= 0 || sh <= 0) return null
        val buf = java.nio.ByteBuffer.allocateDirect(sw * sh * 8)
            .order(java.nio.ByteOrder.nativeOrder())
        val copied = runCatching { f16.copyPixelsToBuffer(buf) }.isSuccess
        f16.takeIf { !it.isRecycled }?.recycle()
        if (!copied) return null
        buf.rewind()
        val all = buf.asShortBuffer()
        return exportHdrCore(sw, sh, rot, mirror, gamut, tone, cancelled, onProgress) { sy, rows ->
            val d = all.duplicate()
            d.position(sy * sw * 4)
            d.limit((sy + rows) * sw * 4)
            d.slice()
        }
    }

    /** 1:1 细节补丁：RGBA_F16 线性补丁 → SDR 底图（与预览同源） */
    fun applyF16Bitmap(f16: Bitmap, gamut: Int, tone: ToneSettings): Bitmap? {
        if (f16.config != Bitmap.Config.RGBA_F16) return null
        val w = f16.width; val h = f16.height
        val cnt = w * h
        val buf = java.nio.ByteBuffer.allocateDirect(cnt * 8).order(java.nio.ByteOrder.nativeOrder())
        val copied = runCatching { f16.copyPixelsToBuffer(buf) }.isSuccess
        if (!copied) { f16.recycle(); return null }
        f16.recycle()
        buf.rewind()
        val sb = buf.asShortBuffer()
        val out = IntArray(cnt)
        val p = HdrPrep(tone)
        runParallel(h) { y0, y1 ->
            val tmp = FloatArray(3)
            val o = IntArray(2)
            for (y in y0 until y1) {
                val row = y * w
                for (x in 0 until w) {
                    val pi = (row + x) * 4
                    val lr = android.util.Half.toFloat(sb.get(pi))
                    val lg = android.util.Half.toFloat(sb.get(pi + 1))
                    val lb = android.util.Half.toFloat(sb.get(pi + 2))
                    gradeHdrLinearPixel(lr, lg, lb, gamut, p, tmp)
                    hdrBasePixel(tmp[0], tmp[1], tmp[2], x, y, o)
                    out[row + x] = o[0]
                }
            }
        }
        return runCatching {
            Bitmap.createBitmap(out, w, h, Bitmap.Config.ARGB_8888).apply { setHasAlpha(false) }
        }.getOrNull()
    }

    /** 1:1 细节补丁（True HDR）：RGBA_F16 线性补丁 → 影调后的 RGBA_F16 线性补丁 */
    fun gradeF16Hdr(f16: Bitmap, gamut: Int, tone: ToneSettings): Bitmap? {
        if (f16.config != Bitmap.Config.RGBA_F16) return null
        val w = f16.width; val h = f16.height
        val cnt = w * h
        val buf = java.nio.ByteBuffer.allocateDirect(cnt * 8).order(java.nio.ByteOrder.nativeOrder())
        val copied = runCatching { f16.copyPixelsToBuffer(buf) }.isSuccess
        if (!copied) { f16.recycle(); return null }
        f16.recycle()
        buf.rewind()
        val sb = buf.asShortBuffer()
        val outBuf = java.nio.ByteBuffer.allocateDirect(cnt * 8).order(java.nio.ByteOrder.nativeOrder())
        val osb = outBuf.asShortBuffer()
        val alpha = android.util.Half.toHalf(1f)
        val p = HdrPrep(tone)
        runParallel(h) { y0, y1 ->
            val tmp = FloatArray(3)
            for (y in y0 until y1) {
                val row = y * w
                for (x in 0 until w) {
                    val pi = (row + x) * 4
                    val lr = android.util.Half.toFloat(sb.get(pi))
                    val lg = android.util.Half.toFloat(sb.get(pi + 1))
                    val lb = android.util.Half.toFloat(sb.get(pi + 2))
                    gradeHdrLinearPixel(lr, lg, lb, gamut, p, tmp)
                    osb.put(pi, android.util.Half.toHalf(tmp[0]))
                    osb.put(pi + 1, android.util.Half.toHalf(tmp[1]))
                    osb.put(pi + 2, android.util.Half.toHalf(tmp[2]))
                    osb.put(pi + 3, alpha)
                }
            }
        }
        return runCatching {
            val cs = android.graphics.ColorSpace.get(android.graphics.ColorSpace.Named.LINEAR_EXTENDED_SRGB)
            Bitmap.createBitmap(w, h, Bitmap.Config.RGBA_F16, false, cs).apply {
                copyPixelsFromBuffer(outBuf)
            }
        }.getOrNull()
    }
}