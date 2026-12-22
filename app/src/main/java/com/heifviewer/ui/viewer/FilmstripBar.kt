package com.heifviewer.ui.viewer

import android.animation.ValueAnimator
import android.content.Context
import com.heifviewer.ui.Curves
import com.heifviewer.ui.Motion
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import com.heifviewer.ui.Theme
import com.heifviewer.ui.dp
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * 大图模式底部的缩略条（对标 iOS 相册）。
 *
 * 只画不接触摸：手指位移由 [ViewerRoot] 统一收，再折算成 [pos]，
 * 这样"条上的位置"和"主图的位移"永远是同一个数，不会两套坐标系对不上。
 *
 * 几何从 iOS 截图按 1206 宽折算：普通缩略图 60×91（≈屏宽 5%）、选中 90×86、
 * 缝 9、选中两侧各多留约 40。换算到 dp 就是下面这几条。
 */
class FilmstripBar @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    interface Provider {
        fun photoCount(): Int

        /** 同步拿一张；缓存命中就返回，没有就 null（不许在这解码） */
        fun thumbAt(i: Int): Bitmap?

        /** 异步要一张，好了回调；同一下标别重复排队 */
        fun requestThumb(i: Int, onReady: (Bitmap?) -> Unit)
    }

    var provider: Provider? = null

    /** 连续位置：0 = 第一张，1.0 = 第二张，0.4 = 正滑向第二张 40% */
    var pos: Float = 0f
        set(value) {
            if (value == field) return
            field = value
            invalidate()
        }

    private val itemW = context.dp(32f)
    private val itemH = context.dp(48f)
    private val selW = context.dp(48f)
    private val selH = context.dp(46f)
    private val gap = context.dp(5f)
    private val selGap = context.dp(16f)
    private val bandPad = context.dp(9f)

    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG).apply { isAntiAlias = true }
    private val plate = Paint(Paint.ANTI_ALIAS_FLAG)
    private val clipPath = Path()
    private val rect = RectF()
    private val srcRect = Rect()

    private val cache = HashMap<Int, Bitmap>()
    private val pending = HashSet<Int>()

    private var xs = FloatArray(0)
    private var winLo = 0
    private var winHi = -1
    private var anchorX = 0f

    init {
        alpha = 0f
        setPlate()
    }

    // ------------------------------------------------------------------ 对外

    fun setShown(shown: Boolean, animate: Boolean = true) {
        animate().cancel()
        if (!animate) {
            alpha = if (shown) 1f else 0f
            return
        }
        animate().alpha(if (shown) 1f else 0f)
            .setDuration(if (shown) Motion.CHROME_IN_MS else Motion.CHROME_OUT_MS)
            .setInterpolator(if (shown) Curves.Decel else Curves.Standard)
            .start()
    }

    private var posAnim: ValueAnimator? = null

    /** 点选缩略图时让缩略条自身也滑到选中项，而不是一下子跳过去 */
    fun animatePosTo(target: Float, duration: Long = 240L) {
        stopPosAnim()
        if (abs(target - pos) < 0.01f) {
            pos = target
            return
        }
        val a = ValueAnimator.ofFloat(pos, target)
        a.duration = duration
        a.interpolator = Curves.Decel
        a.addUpdateListener { pos = it.animatedValue as Float }
        a.start()
        posAnim = a
    }

    fun stopPosAnim() {
        posAnim?.cancel()
        posAnim = null
    }

    /** 占位色取调色板格子色，深浅主题自动跟随 */
    fun setPlate() {
        plate.color = Theme.palette.cell
        invalidate()
    }

    /** 手指是不是落在条上（纵向给足余量，不用非得点在缩略图正中） */
    fun hit(x: Float, y: Float): Boolean {
        if (alpha < 0.35f) return false
        if (x < 0f || x > width) return false
        val top = (height - selH) / 2f - bandPad
        val bottom = (height + selH) / 2f + bandPad
        return y in top..bottom
    }

    /** 手指横向位移折成位置变化：拖右 = 往前翻 */
    fun posDeltaFor(dx: Float): Float = -dx / (itemW + gap)

    fun indexAt(x: Float): Int {
        val n = provider?.photoCount() ?: 0
        if (n <= 0) return 0
        layout()
        var best = 0
        var bestD = Float.MAX_VALUE
        for (i in winLo..winHi) {
            val d = abs(viewX(i) - x)
            if (d < bestD) { bestD = d; best = i }
        }
        return best
    }

    fun invalidateThumbs() {
        cache.clear()
        pending.clear()
        invalidate()
    }

    // ------------------------------------------------------------------ 几何

    private fun prox(i: Int): Float {
        val raw = (1f - abs(i - pos)).coerceAtLeast(0f)
        return raw * raw * (3f - 2f * raw) // smoothstep：放大只发生在正中附近
    }

    private fun wOf(i: Int): Float = itemW + (selW - itemW) * prox(i)

    private fun hOf(i: Int): Float = itemH + (selH - itemH) * prox(i)

    /** 算可见窗口里每一张的中心（相对锚点），锚点就是 pos 那一张的位置 */
    private fun layout() {
        val n = provider?.photoCount() ?: 0
        if (n <= 0) { winLo = 0; winHi = -1; anchorX = 0f; return }
        val reach = (width / (itemW + gap) / 2f).toInt() + 6
        winLo = (floor(pos).toInt() - reach).coerceAtLeast(0)
        winHi = (ceil(pos).toInt() + reach).coerceAtMost(n - 1)
        val count = winHi - winLo + 1
        if (xs.size < count) xs = FloatArray(count)
        // 相对 winLo 的原点累积；origin 之后用 anchorX 归一，所以整体平移是连续的
        var x = 0f
        for (i in winLo..winHi) {
            val k = i - winLo
            if (k > 0) {
                val extra = selGap * max(prox(i - 1), prox(i))
                x += (wOf(i - 1) + wOf(i)) * 0.5f + gap + extra
            }
            xs[k] = x
        }
        val lo = floor(pos).toInt().coerceIn(winLo, winHi)
        val frac = pos - lo
        anchorX = xs[lo - winLo]
        if (lo + 1 <= winHi) anchorX += (xs[lo + 1 - winLo] - anchorX) * frac
    }

    private fun viewX(i: Int): Float = width / 2f + (xs[i - winLo] - anchorX)

    // ------------------------------------------------------------------ 画

    override fun onDraw(canvas: Canvas) {
        val n = provider?.photoCount() ?: return
        if (n <= 0 || width == 0) return
        layout()
        if (winHi < winLo) return
        val cy = height / 2f
        for (i in winLo..winHi) {
            val w = wOf(i)
            val h = hOf(i)
            val cx = viewX(i)
            if (cx + w / 2f < -w || cx - w / 2f > width + w) continue
            rect.set(cx - w / 2f, cy - h / 2f, cx + w / 2f, cy + h / 2f)
            val r = w * 0.13f
            clipPath.reset()
            clipPath.addRoundRect(rect, r, r, Path.Direction.CW)
            canvas.save()
            canvas.clipPath(clipPath)
            val bmp = bitmapFor(i)
            if (bmp != null && !bmp.isRecycled) {
                val want = w / h
                val have = bmp.width.toFloat() / bmp.height
                if (have > want) {
                    val cw = (bmp.height * want).toInt().coerceAtLeast(1)
                    val left = (bmp.width - cw) / 2
                    srcRect.set(left, 0, left + cw, bmp.height)
                } else {
                    val ch = (bmp.width / want).toInt().coerceAtLeast(1)
                    val top = (bmp.height - ch) / 2
                    srcRect.set(0, top, bmp.width, top + ch)
                }
                canvas.drawBitmap(bmp, srcRect, rect, bitmapPaint)
            } else {
                canvas.drawRect(rect, plate)
            }
            canvas.restore()
        }
    }

    private fun bitmapFor(i: Int): Bitmap? {
        cache[i]?.let { if (!it.isRecycled) return it }
        val p = provider ?: return null
        p.thumbAt(i)?.let {
            if (!it.isRecycled) cache[i] = it
            return it
        }
        if (pending.add(i)) {
            p.requestThumb(i) { bmp ->
                pending.remove(i)
                if (bmp != null) {
                    cache[i] = bmp
                    invalidate()
                }
            }
        }
        return null
    }

    /** 目标页换成 op 时把远处的缩略图丢掉，278 张全留着太占内存 */
    fun trim(keepCenter: Int) {
        if (cache.size <= 24) return
        val it = cache.keys.iterator()
        while (it.hasNext()) {
            val k = it.next()
            if (abs(k - keepCenter) > 16) it.remove()
        }
    }
}
