package com.heifviewer.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.view.View
import android.view.ViewGroup
import kotlin.math.roundToInt

/**
 * 毛玻璃背板。
 *
 * 系统没有给"模糊窗口背后的内容"的公有 API（`Window#setBackgroundBlurRadius` 只对
 * 独立窗口在 31+ 生效，而且各家 ROM 表现不一），所以这里用老但可靠的做法：
 * 把要透出来的那层 **自己抓一张快照 → 缩到 1/7 → 做三次盒式模糊（≈高斯）→ 放大贴回去**。
 *
 * 四个要点：
 * 1. 一定先缩再模糊。在 1440×2160 的原图上做卷积是几百万次乘加，缩到 205×308 之后
 *    只有六万多像素，六趟模糊加起来不到 1ms —— 这个操作可以放在展开动画的起点做，不掉帧。
 * 2. 放大回屏幕时靠双线性把残余的方块磨平，观感和真高斯几乎一样。
 * 3. 抓的是**实时画面**，不是一张预先存的图：网格换了列数、换了排序，玻璃下透出来的
 *    也永远是对的内容。
 * 4. 模糊之后补一档饱和度，和 iOS 材质一样把背板的颜色提上来 —— 否则深色相册糊完
 *    只剩一片灰，玻璃就成了黑塑料。
 */
object Frost {

    /** 背板缩到屏幕的这个比例再模糊 —— 数值统一在 [Material] 里定 */
    const val SCALE = Material.FROST_SCALE

    /** 模糊半径（按缩小后的像素算，与屏幕密度无关） */
    private const val RADIUS = Material.FROST_RADIUS

    /**
     * 背板饱和度。
     *
     * iOS 的材质不只模糊，还会把背板的颜色"提"上来一档 —— 玻璃底下是灰的，
     * 上面的白字就跟着发灰。深色相册里这条尤其重要：缩略图本来就不亮，
     * 模糊 + 压黑之后几乎没有颜色，玻璃看起来就是一块黑塑料。
     */
    private const val SATURATE = Material.FROST_SAT

    /**
     * 抓 [root] 当前画面并模糊。
     *
     * [exclude] 是"不要拍进去"的那一层 —— 面板自己是覆盖全屏的，不排除就会把自己的
     * 旧帧拍进背板里，展开时看到的是"镜子里的镜子"。
     */
    fun backdrop(root: ViewGroup, exclude: View? = null): Bitmap? =
        backdrop(root, listOfNotNull(exclude))

    fun backdrop(root: ViewGroup, excludes: Collection<View>): Bitmap? {
        val raw = capture(root, SCALE, excludes) ?: return null
        val blurred = blur(raw, RADIUS) ?: return raw
        if (blurred !== raw) raw.recycle()
        val tuned = saturate(blurred, SATURATE)
        if (tuned != null && tuned !== blurred) blurred.recycle()
        return tuned ?: blurred
    }

    /** 饱和度调整。失败返回 null，调用方沿用原图 */
    fun saturate(src: Bitmap, factor: Float): Bitmap? = runCatching {
        val out = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
        val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        paint.colorFilter = ColorMatrixColorFilter(ColorMatrix().apply { setSaturation(factor) })
        Canvas(out).drawBitmap(src, 0f, 0f, paint)
        out
    }.getOrNull()

    fun capture(v: View, scale: Float, exclude: View? = null): Bitmap? =
        capture(v, scale, listOfNotNull(exclude))

    fun capture(v: View, scale: Float, excludes: Collection<View>): Bitmap? {
        if (v.width <= 0 || v.height <= 0) return null
        // 多留一个像素：卡片右/下沿乘完 SCALE 可能比位图宽一点点，
        // 差这一像素就会在卡片边上留一条缝
        val w = ((v.width * scale).roundToInt() + 1).coerceAtLeast(2)
        val h = ((v.height * scale).roundToInt() + 1).coerceAtLeast(2)
        val bmp = runCatching {
            Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        }.getOrNull() ?: return null
        val c = Canvas(bmp)
        c.scale(scale, scale)
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) {
                val ch = v.getChildAt(i)
                if (ch in excludes || ch.visibility != View.VISIBLE || ch.alpha <= 0.01f) continue
                c.save()
                c.translate(ch.left.toFloat() + ch.translationX, ch.top.toFloat() + ch.translationY)
                ch.draw(c)
                c.restore()
            }
        } else {
            v.draw(c)
        }
        return bmp
    }

    /** 三次盒式模糊，逼近高斯。失败返回 null（调用方自己回落到纯色卡面） */
    fun blur(src: Bitmap, radius: Int): Bitmap? = runCatching {
        val w = src.width
        val h = src.height
        if (w < 2 || h < 2) return src
        val r = radius.coerceAtLeast(1)
        val px = IntArray(w * h)
        src.getPixels(px, 0, w, 0, 0, w, h)
        val tmp = IntArray(w * h)
        repeat(3) {
            pass(px, tmp, w, h, r, horizontal = true)
            pass(tmp, px, w, h, r, horizontal = false)
        }
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        out.setPixels(px, 0, w, 0, 0, w, h)
        out
    }.getOrNull()

    /**
     * 分离式盒式模糊一趟。
     *
     * 用滑动窗口维护一条线上的 RGBA 累加和，每个像素只做 4 次加减，
     * 与半径无关 —— 半径给多大都不会变慢。
     */
    private fun pass(src: IntArray, dst: IntArray, w: Int, h: Int, r: Int, horizontal: Boolean) {
        val len = if (horizontal) w else h
        val lines = if (horizontal) h else w
        val step = if (horizontal) 1 else w
        val lineStep = if (horizontal) w else 1
        val win = 2 * r + 1
        for (y in 0 until lines) {
            val base = y * lineStep
            var a = 0
            var rr = 0
            var g = 0
            var b = 0
            for (i in -r..r) {
                val p = src[base + i.coerceIn(0, len - 1) * step]
                a += (p ushr 24) and 0xFF
                rr += (p shr 16) and 0xFF
                g += (p shr 8) and 0xFF
                b += p and 0xFF
            }
            for (i in 0 until len) {
                dst[base + i * step] =
                    ((a / win) shl 24) or ((rr / win) shl 16) or ((g / win) shl 8) or (b / win)
                val out = src[base + (i - r).coerceIn(0, len - 1) * step]
                val inn = src[base + (i + r + 1).coerceIn(0, len - 1) * step]
                a += ((inn ushr 24) and 0xFF) - ((out ushr 24) and 0xFF)
                rr += ((inn shr 16) and 0xFF) - ((out shr 16) and 0xFF)
                g += ((inn shr 8) and 0xFF) - ((out shr 8) and 0xFF)
                b += (inn and 0xFF) - (out and 0xFF)
            }
        }
    }
}
