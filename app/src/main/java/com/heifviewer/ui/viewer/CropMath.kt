package com.heifviewer.ui.viewer

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/** 裁切比例档位。ratio 单位是宽/高；ORIGINAL/FREE 为 null。 */
enum class AspectMode(val label: String, val ratio: Float?) {
    ORIGINAL("原始", null),
    FREE("自由", -1f),
    R1_1("1:1", 1f),
    R16_9("16:9", 16f / 9f),
    R5_4("5:4", 5f / 4f),
    R7_5("7:5", 7f / 5f),
    R4_3("4:3", 4f / 3f),
    R5_3("5:3", 5f / 3f),
    R3_2("3:2", 3f / 2f),
    R9_16("9:16", 9f / 16f),
    R4_5("4:5", 4f / 5f),
    R5_7("5:7", 5f / 7f),
    R3_4("3:4", 3f / 4f),
    R3_5("3:5", 3f / 5f),
    R2_3("2:3", 2f / 3f);

    val fixedRatio: Float? get() = ratio?.takeIf { it > 0f }
    val isFree: Boolean get() = this == FREE
    val isOriginal: Boolean get() = this == ORIGINAL

    /** 横向固定比例（宽 > 高） */
    val isLandscape: Boolean get() = (fixedRatio ?: 0f) > 1.001f
    /** 纵向固定比例（宽 < 高） */
    val isPortrait: Boolean get() = (fixedRatio ?: 1f) in 0.001f..0.999f
}

/**
 * 非破坏裁切参数。
 * 坐标基准：原图正立坐标系（EXIF / HEIF 方向已修正）。
 * 渲染顺序固定：水平镜像 → 顺时针旋转 quarter×90° → 拉直 straighten（绕裁剪中心并自动放大防黑角）→ 裁切 rect。
 */
data class CropState(
    val quarter: Int = 0,
    val flipH: Boolean = false,
    val straighten: Float = 0f,
    val vPersp: Float = 0f,
    val hPersp: Float = 0f,
    val aspect: AspectMode = AspectMode.ORIGINAL,
    val left: Float = 0f,
    val top: Float = 0f,
    val right: Float = 1f,
    val bottom: Float = 1f
) {
    val isIdentity: Boolean
        get() = quarter % 4 == 0 && !flipH && abs(straighten) < 0.05f &&
                abs(vPersp) < 0.05f && abs(hPersp) < 0.05f &&
                left <= 0.0005f && top <= 0.0005f && right >= 0.9995f && bottom >= 0.9995f

    fun rectF(): RectF = RectF(left, top, right, bottom)
}

object CropMath {

    fun orientedSize(w: Int, h: Int, quarter: Int): IntArray =
        if (((quarter % 4) + 4) % 4 % 2 == 1) intArrayOf(h, w) else intArrayOf(w, h)

    private fun rad(deg: Float): Float = deg * (Math.PI.toFloat() / 180f)

    /** 正立图（源）→ 经过“水平镜像 + 顺时针旋转 quarter×90°”后的坐标 */
    fun sourceToOrientedMatrix(srcW: Int, srcH: Int, quarter: Int, flipH: Boolean): Matrix {
        val o = orientedSize(srcW, srcH, quarter)
        val cx = srcW / 2f
        val cy = srcH / 2f
        val ox = o[0] / 2f
        val oy = o[1] / 2f
        val m = Matrix()
        m.postTranslate(-cx, -cy)
        val q = ((quarter % 4) + 4) % 4
        if (q != 0) m.postRotate(q * 90f)
        // 镜像作用在当前画面坐标，保证任意旋转角度下“水平翻转”都是左右翻转
        if (flipH) m.postScale(-1f, 1f)
        m.postTranslate(ox, oy)
        return m
    }

    /**
     * 拉直后为保证裁剪框内不出现空白，需要绕裁剪中心放大的最小倍数。
     * 对裁剪框四角做逆旋转，算出让它们仍落在原图范围内的最小值；非零角度额外加 0.2% 安全边。
     */
    fun coverScale(orientedW: Int, orientedH: Int, crop: RectF, angleDeg: Float): Float {
        if (abs(angleDeg) < 0.01f) return 1f
        val cx = (crop.left + crop.right) / 2f
        val cy = (crop.top + crop.bottom) / 2f
        val a = -rad(angleDeg)
        val ca = cos(a)
        val sa = sin(a)
        var s = 1f
        val xs = floatArrayOf(crop.left, crop.right)
        val ys = floatArrayOf(crop.top, crop.bottom)
        for (px in xs) for (py in ys) {
            val dx = px - cx
            val dy = py - cy
            val vx = dx * ca - dy * sa
            val vy = dx * sa + dy * ca
            if (vx > 0.0001f && orientedW - cx > 0.0001f) s = max(s, vx / (orientedW - cx))
            if (vx < -0.0001f && cx > 0.0001f) s = max(s, -vx / cx)
            if (vy > 0.0001f && orientedH - cy > 0.0001f) s = max(s, vy / (orientedH - cy))
            if (vy < -0.0001f && cy > 0.0001f) s = max(s, -vy / cy)
        }
        return s * 1.002f
    }

    fun cropPx(state: CropState, orientedW: Int, orientedH: Int): RectF = RectF(
        state.left * orientedW, state.top * orientedH,
        state.right * orientedW, state.bottom * orientedH
    )

    /** 垂直 / 水平透视：把裁剪框矩形四角投到中心对称的梯形；值为 ±100，强度上限 32% */
    private fun perspectiveMap(w: Float, h: Float, v: Float, hz: Float): Matrix? {
        if (abs(v) < 0.01f && abs(hz) < 0.01f) return null
        val ky = (v / 100f).coerceIn(-1f, 1f) * 0.32f
        val kx = (hz / 100f).coerceIn(-1f, 1f) * 0.32f
        val hw = w / 2f
        val hh = h / 2f
        val src = floatArrayOf(-hw, -hh, hw, -hh, hw, hh, -hw, hh)
        val dst = floatArrayOf(
            -hw * (1f - ky), -hh * (1f - kx),
             hw * (1f - ky), -hh * (1f + kx),
             hw * (1f + ky),  hh * (1f + kx),
            -hw * (1f + ky),  hh * (1f - kx)
        )
        val m = Matrix()
        return if (m.setPolyToPoly(src, 0, dst, 0, 4)) m else null
    }

    /** 3×3 投影矩阵求逆；Android Matrix.invert 对透视项支持不稳，这里直接按伴随矩阵算 */
    private fun invertProj(v: FloatArray): FloatArray? {
        val a = v[0]; val b = v[1]; val c = v[2]
        val d = v[3]; val e = v[4]; val f = v[5]
        val g = v[6]; val h = v[7]; val i = v[8]
        val A = e * i - f * h
        val B = -(d * i - f * g)
        val C = d * h - e * g
        val det = a * A + b * B + c * C
        if (abs(det) < 1e-12f) return null
        val k = 1f / det
        return floatArrayOf(
            A * k, -(b * i - c * h) * k, (b * f - c * e) * k,
            B * k, (a * i - c * g) * k, -(a * f - c * d) * k,
            C * k, -(a * h - b * g) * k, (a * e - b * d) * k
        )
    }

    private fun coversCrop(m: Matrix, s: Float, cropW: Float, cropH: Float,
                           ow: Int, oh: Int): Boolean {
        val full = Matrix(m)
        full.postScale(s, s)
        val vals = FloatArray(9)
        full.getValues(vals)
        val inv = invertProj(vals) ?: return false
        val xs = floatArrayOf(-cropW / 2f, cropW / 2f, cropW / 2f, -cropW / 2f)
        val ys = floatArrayOf(-cropH / 2f, -cropH / 2f, cropH / 2f, cropH / 2f)
        for (k in 0..3) {
            val ox = xs[k]; val oy = ys[k]
            val w = inv[6] * ox + inv[7] * oy + inv[8]
            if (abs(w) < 1e-9f) return false
            val x = (inv[0] * ox + inv[1] * oy + inv[2]) / w
            val y = (inv[3] * ox + inv[4] * oy + inv[5]) / w
            if (x < -0.001f || x > ow + 0.001f || y < -0.001f || y > oh + 0.001f) return false
        }
        return true
    }

    private fun warpedCoverScale(m: Matrix, cropW: Float, cropH: Float,
                                 ow: Int, oh: Int): Float {
        if (coversCrop(m, 1f, cropW, cropH, ow, oh)) return 1f
        var lo = 1f
        var hi = 1.4f
        while (!coversCrop(m, hi, cropW, cropH, ow, oh) && hi < 10f) hi *= 1.4f
        repeat(22) {
            val mid = (lo + hi) / 2f
            if (coversCrop(m, mid, cropW, cropH, ow, oh)) hi = mid else lo = mid
        }
        return hi * 1.002f
    }

    /**
     * 正立图坐标 → 最终裁切输出坐标（输出宽高 = 裁剪框在正立图中的像素宽高）
     *
     * 垂直/水平透视固定在整张正立图的坐标系里（以整图中心为轴、以整图宽高为参考），
     * 裁剪框只负责从已经透视好的画面里取景；改变裁剪框的位置/大小/比例不会重新施加透视，
     * 因此画面各处的水平/垂直畸变关系保持不变（仅跟随视图做整体平移和等比缩放）。
     */
    fun orientedToCropSpaceMatrix(state: CropState, orientedW: Int, orientedH: Int): Matrix {
        val crop = cropPx(state, orientedW, orientedH)
        val cw = crop.width()
        val ch = crop.height()
        val cx = (crop.left + crop.right) / 2f
        val cy = (crop.top + crop.bottom) / 2f
        val imgCx = orientedW / 2f
        val imgCy = orientedH / 2f
        val m = Matrix()
        // 1. 正立图绝对坐标 → 以整图中心为原点的坐标
        m.postTranslate(-imgCx, -imgCy)
        // 2. 整图级透视（与裁剪框无关），并一次性放大到铺满整张图，保证任何裁剪区域都不露黑角
        val persp = perspectiveMap(orientedW.toFloat(), orientedH.toFloat(), state.vPersp, state.hPersp)
        if (persp != null) {
            m.postConcat(persp)
            val sFull = warpedCoverScale(m, orientedW.toFloat(), orientedH.toFloat(), orientedW, orientedH)
            if (abs(sFull - 1f) >= 0.0001f) m.postScale(sFull, sFull)
        }
        // 3. 对齐到裁剪框中心（透视后的整图坐标里，裁剪框是固定的取景窗口）
        m.postTranslate(-(cx - imgCx), -(cy - imgCy))
        // 4. 拉直：绕裁剪框中心旋转
        if (abs(state.straighten) >= 0.01f) m.postRotate(state.straighten)
        val warped = abs(state.straighten) >= 0.01f || persp != null
        val s = if (warped) warpedCoverScale(m, cw, ch, orientedW, orientedH) else 1f
        if (abs(s - 1f) >= 0.0001f) m.postScale(s, s)
        m.postTranslate(cw / 2f, ch / 2f)
        return m
    }

    /** 拉直 / 垂直透视 / 水平透视为了不露黑角而整体放大的倍率（无变形时为 1） */
    private fun warpTotalScale(state: CropState, ow: Int, oh: Int): Float {
        if (abs(state.straighten) < 0.01f && abs(state.vPersp) < 0.01f && abs(state.hPersp) < 0.01f) return 1f
        val crop = cropPx(state, ow, oh)
        val cw = crop.width()
        val ch = crop.height()
        if (cw <= 0f || ch <= 0f) return 1f
        val cx = (crop.left + crop.right) / 2f
        val cy = (crop.top + crop.bottom) / 2f
        val imgCx = ow / 2f
        val imgCy = oh / 2f
        val m = Matrix()
        m.postTranslate(-imgCx, -imgCy)
        var total = 1f
        val persp = perspectiveMap(ow.toFloat(), oh.toFloat(), state.vPersp, state.hPersp)
        if (persp != null) {
            m.postConcat(persp)
            val sFull = warpedCoverScale(m, ow.toFloat(), oh.toFloat(), ow, oh)
            if (abs(sFull - 1f) >= 0.0001f) m.postScale(sFull, sFull)
            total *= sFull
        }
        m.postTranslate(-(cx - imgCx), -(cy - imgCy))
        if (abs(state.straighten) >= 0.01f) m.postRotate(state.straighten)
        val s = warpedCoverScale(m, cw, ch, ow, oh)
        if (abs(s - 1f) >= 0.0001f) m.postScale(s, s)
        total *= s
        return total.coerceAtLeast(0.05f)
    }

    fun outputSize(state: CropState, orientedW: Int, orientedH: Int): IntArray {
        val crop = cropPx(state, orientedW, orientedH)
        val scale = warpTotalScale(state, orientedW, orientedH)
        return intArrayOf(
            max(1, (crop.width() / scale).roundToInt()),
            max(1, (crop.height() / scale).roundToInt())
        )
    }

    /**
     * 正立图坐标 → 最终裁切输出坐标（真实输出分辨率）。
     * 拉直 / 透视会按 cover 放大倍率等比折算输出像素，避免把原图二次放大成虚高分辨率。
     */
    fun orientedToOutputMatrix(state: CropState, orientedW: Int, orientedH: Int): Matrix {
        val m = orientedToCropSpaceMatrix(state, orientedW, orientedH)
        val crop = cropPx(state, orientedW, orientedH)
        val cw = crop.width()
        val ch = crop.height()
        if (cw > 0f && ch > 0f) {
            val sz = outputSize(state, orientedW, orientedH)
            m.postScale(sz[0] / cw, sz[1] / ch)
        }
        return m
    }

    /**
     * 把正立原图/预览按状态渲染成最终裁切结果（全分辨率导出 & 预览共用同一套矩阵数学）。
     * 返回新 Bitmap（或当轴对齐裁切时可能是 src 的拷贝/共享）；调用方负责回收。
     */
    fun renderCropped(src: Bitmap, state: CropState): Bitmap? = runCatching {
        if (src.width <= 0 || src.height <= 0) return null
        val o = orientedSize(src.width, src.height, state.quarter)
        val ow = o[0]
        val oh = o[1]
        val crop = cropPx(state, ow, oh)
        val outW = max(1, crop.width().roundToInt())
        val outH = max(1, crop.height().roundToInt())

        // 最快的轴对齐路径：无镜像/旋转/拉直，直接裁像素
        if (state.quarter % 4 == 0 && !state.flipH && abs(state.straighten) < 0.01f &&
            abs(state.vPersp) < 0.01f && abs(state.hPersp) < 0.01f) {
            val x = crop.left.roundToInt().coerceIn(0, max(0, src.width - 1))
            val y = crop.top.roundToInt().coerceIn(0, max(0, src.height - 1))
            val w = outW.coerceAtMost(src.width - x)
            val h = outH.coerceAtMost(src.height - y)
            val bmp = Bitmap.createBitmap(src, x, y, w, h)
            if (bmp === src) src.copy(Bitmap.Config.ARGB_8888, false) else bmp
        } else {
            val out = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(out)
            val orientM = sourceToOrientedMatrix(src.width, src.height, state.quarter, state.flipH)
            val outM = orientedToOutputMatrix(state, ow, oh)
            val total = Matrix()
            total.setConcat(outM, orientM)
            val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG or Paint.ANTI_ALIAS_FLAG)
            canvas.drawBitmap(src, total, paint)
            out
        }
    }.getOrNull()

    /** HDR 线性 F16 裁切：保留 F16 像素与矩阵几何，供 HDR 影调导出使用 */
    fun renderCroppedF16(src: Bitmap, state: CropState): Bitmap? = runCatching {
        if (src.width <= 0 || src.height <= 0) return null
        val o = orientedSize(src.width, src.height, state.quarter)
        val ow = o[0]
        val oh = o[1]
        val crop = cropPx(state, ow, oh)
        val outW = max(1, crop.width().roundToInt())
        val outH = max(1, crop.height().roundToInt())
        if (state.quarter % 4 == 0 && !state.flipH && abs(state.straighten) < 0.01f &&
            abs(state.vPersp) < 0.01f && abs(state.hPersp) < 0.01f) {
            val x = crop.left.roundToInt().coerceIn(0, max(0, src.width - 1))
            val y = crop.top.roundToInt().coerceIn(0, max(0, src.height - 1))
            val w = outW.coerceAtMost(src.width - x)
            val h = outH.coerceAtMost(src.height - y)
            val bmp = Bitmap.createBitmap(src, x, y, w, h)
            if (bmp === src) Bitmap.createBitmap(src, x, y, w, h, null, false)
            else if (bmp.config != Bitmap.Config.RGBA_F16) {
                val f = Bitmap.createBitmap(w, h, Bitmap.Config.RGBA_F16)
                Canvas(f).drawBitmap(bmp, 0f, 0f, Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG))
                bmp.recycle()
                f
            } else bmp
        } else {
            val out = Bitmap.createBitmap(outW, outH, Bitmap.Config.RGBA_F16)
            val canvas = Canvas(out)
            val orientM = sourceToOrientedMatrix(src.width, src.height, state.quarter, state.flipH)
            val outM = orientedToOutputMatrix(state, ow, oh)
            val total = Matrix()
            total.setConcat(outM, orientM)
            val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG or Paint.ANTI_ALIAS_FLAG)
            canvas.drawBitmap(src, total, paint)
            out
        }
    }.getOrNull()

    /** 改变比例档位：固定比例/原始时按画面中心取最大内接矩形 */
    fun withAspect(state: CropState, mode: AspectMode, orientedW: Int, orientedH: Int): CropState {
        if (mode.isFree) return state.copy(aspect = mode)
        if (mode.isOriginal) return state.copy(aspect = mode, left = 0f, top = 0f, right = 1f, bottom = 1f)
        val r = mode.fixedRatio ?: return state
        val imgR = orientedW.toFloat() / orientedH
        val w: Float
        val h: Float
        if (imgR > r) { h = 1f; w = (r / imgR).coerceAtMost(1f) }
        else { w = 1f; h = (imgR / r).coerceAtMost(1f) }
        val l = (1f - w) / 2f
        val t = (1f - h) / 2f
        return state.copy(aspect = mode, left = l, top = t, right = l + w, bottom = t + h)
    }

    /** 横纵互换：比例档位旋转 90° 后的对应档位 */
    fun rotateAspect(mode: AspectMode): AspectMode = when (mode) {
        AspectMode.R16_9 -> AspectMode.R9_16
        AspectMode.R9_16 -> AspectMode.R16_9
        AspectMode.R5_4 -> AspectMode.R4_5
        AspectMode.R4_5 -> AspectMode.R5_4
        AspectMode.R7_5 -> AspectMode.R5_7
        AspectMode.R5_7 -> AspectMode.R7_5
        AspectMode.R4_3 -> AspectMode.R3_4
        AspectMode.R3_4 -> AspectMode.R4_3
        AspectMode.R5_3 -> AspectMode.R3_5
        AspectMode.R3_5 -> AspectMode.R5_3
        AspectMode.R3_2 -> AspectMode.R2_3
        AspectMode.R2_3 -> AspectMode.R3_2
        else -> mode
    }

    /** 顺时针旋转 90°：旋转裁切框（新坐标 = old上右下左）并交换比例档位 */
    fun rotate90(state: CropState): CropState {
        val l = (1f - state.bottom).coerceIn(0f, 1f)
        val t = state.left.coerceIn(0f, 1f)
        val r = (1f - state.top).coerceIn(0f, 1f)
        val b = state.right.coerceIn(0f, 1f)
        return state.copy(
            quarter = (state.quarter + 1) % 4,
            aspect = rotateAspect(state.aspect),
            left = l.coerceAtMost(r - 0.001f),
            top = t.coerceAtMost(b - 0.001f),
            right = r.coerceAtLeast(l + 0.001f),
            bottom = b.coerceAtLeast(t + 0.001f)
        )
    }

    /** 逆时针旋转 90°：新坐标 = old左下右上（x'=y，y'=W-x）并交换比例档位 */
    fun rotate270(state: CropState): CropState {
        val l = state.top.coerceIn(0f, 1f)
        val t = (1f - state.right).coerceIn(0f, 1f)
        val r = state.bottom.coerceIn(0f, 1f)
        val b = (1f - state.left).coerceIn(0f, 1f)
        return state.copy(
            quarter = (state.quarter + 3) % 4,
            aspect = rotateAspect(state.aspect),
            left = l.coerceAtMost(r - 0.001f),
            top = t.coerceAtMost(b - 0.001f),
            right = r.coerceAtLeast(l + 0.001f),
            bottom = b.coerceAtLeast(t + 0.001f)
        )
    }

    /** 4×5 显示适配矩阵：源正立图 → 输出裁切图 → 居中装进 dest */
    fun displayMatrix(srcW: Int, srcH: Int, state: CropState, dest: RectF, fitWidth: Boolean = false): Matrix {
        val o = orientedSize(srcW, srcH, state.quarter)
        val ow = o[0]
        val oh = o[1]
        val sz = outputSize(state, ow, oh)
        val fit = if (fitWidth) dest.width() / sz[0] else min(dest.width() / sz[0], dest.height() / sz[1])
        val tx = if (fitWidth) dest.left else dest.left + (dest.width() - sz[0] * fit) / 2f
        val ty = dest.top + (dest.height() - sz[1] * fit) / 2f
        val fitM = Matrix()
        fitM.postScale(fit, fit)
        fitM.postTranslate(tx, ty)
        val orientM = sourceToOrientedMatrix(srcW, srcH, state.quarter, state.flipH)
        val outM = orientedToOutputMatrix(state, ow, oh)
        val totalOrient = Matrix()
        totalOrient.setConcat(outM, orientM)
        val total = Matrix()
        total.setConcat(fitM, totalOrient)
        return total
    }
}

/** 编辑参数记忆用：裁剪状态的轻量序列化 */
fun CropState.encodeCrop(): String =
    "$quarter|$flipH|$straighten|$vPersp|$hPersp|${aspect.name}|$left|$top|$right|$bottom"

fun decodeCrop(s: String?): CropState? {
    if (s.isNullOrBlank()) return null
    val p = s.split('|')
    if (p.size != 10) return null
    return runCatching {
        CropState(
            quarter = p[0].toInt(),
            flipH = p[1].toBoolean(),
            straighten = p[2].toFloat(),
            vPersp = p[3].toFloat(),
            hPersp = p[4].toFloat(),
            aspect = AspectMode.valueOf(p[5]),
            left = p[6].toFloat(),
            top = p[7].toFloat(),
            right = p[8].toFloat(),
            bottom = p[9].toFloat()
        )
    }.getOrNull()
}
